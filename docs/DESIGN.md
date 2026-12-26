# DESIGN.md — ride-app (Tomato Live)

Audience: the 20-minute walkthrough. Every design choice below maps to code or
migrations in the repo. This is derived from `docs/BRIEF.md`, which is the
authoritative source. Where the brief is silent, the assumption is listed
explicitly in §7.

Submission rules: the public repo contains README.md and ARCHITECTURE.md, and
the deployed live link works without the author and stays up until 31 Jan 2027.

---

## 1. Database schema (Flyway migration `db/migration/V1__init.sql`)

PostgreSQL is the source of truth. Redis holds rider locations (GEO) and the
dispatch queue (Streams) only — neither is a source of truth.

```text
app_users (
  id UUID PK DEFAULT gen_random_uuid(),   -- pgcrypto
  email TEXT UNIQUE NOT NULL,
  role TEXT CHECK IN (CUSTOMER, RESTAURANT, RIDER, ADMIN) NOT NULL,
  password_hash TEXT NOT NULL,
  created_at TIMESTAMPTZ
)

riders (
  id UUID PK -> app_users(id),
  capacity INT DEFAULT 2 CHECK (capacity > 0),   -- eval hook rider_capacity default
  status OFFLINE|ONLINE|BUSY DEFAULT OFFLINE,
  last_seen_at TIMESTAMPTZ,                       -- column exists but is not written
                                                  -- by any ping path; offline detection
                                                  -- reads Redis rider:last-seen at read time
  version BIGINT DEFAULT 0,
  updated_at TIMESTAMPTZ
)
-- No reserved_orders / active_orders columns and no capacity CHECK: dropped in
-- Flyway V5 because the counters leaked and drifted. Capacity is counted on
-- demand under SELECT ... FOR UPDATE on the rider row (§dispatch).

orders (
  id UUID PK DEFAULT gen_random_uuid(),
  customer_id UUID -> app_users(id) NOT NULL,
  restaurant_id UUID -> app_users(id),
  rider_id UUID -> app_users(id)  (NULL while unassigned: one order, one rider),
  status PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED,
  total NUMERIC NOT NULL DEFAULT 0,               -- V4: decimal (cents); order JSON
                                                  -- includes id, status, total
  idempotency_key TEXT,                            -- Idempotency-Key header
  dispatch_round INT DEFAULT 1,                    -- V6: offering round
  version BIGINT DEFAULT 0,
  created_at, updated_at TIMESTAMPTZ,
  CONSTRAINT one_order_per_customer_key UNIQUE (customer_id, idempotency_key)
)

offers (
  offer_id UUID PK DEFAULT gen_random_uuid(),     -- offer_id per brief
  order_id UUID -> orders(id) NOT NULL,
  rider_id UUID -> app_users(id) NOT NULL,
  round INT DEFAULT 1,                             -- V6: offering round
  offered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at TIMESTAMPTZ NOT NULL,                -- expiry per brief (TTL default 30s)
  status PENDING|ACCEPTED|EXPIRED|DECLINED DEFAULT PENDING,
  UNIQUE (order_id) WHERE status = 'PENDING'      -- one pending offer per order
)

riders_last_location (unused crash-recovery snapshot; no code path writes it)
restaurants (
  id UUID PK -> app_users(id),      -- Flyway V2
  name TEXT,
  latitude DOUBLE PRECISION NOT NULL,
  longitude DOUBLE PRECISION NOT NULL,
  updated_at TIMESTAMPTZ
)  -- index on (latitude, longitude) for nearest-restaurant search
```

### Constraints that encode the invariants (§3 of CLAUDE.md)

- **One order, one rider**: `rider_id` is one nullable column; the assigning
  conditional UPDATE (`WHERE status='READY' AND rider_id IS NULL`) plus the row
  lock serializes concurrent accepts — the loser matches 0 rows. No Java lock.
- **Rider capacity**: no counter columns (dropped in V5). Capacity is computed
  on demand under `SELECT ... FOR UPDATE` on the rider row as pending unexpired
  offers + orders in `READY`/`PICKED_UP` for that rider, compared against
  `capacity`. Several active orders per rider allowed — there is NO
  one-active-order unique index (deliberate, per the brief).
- **One pending offer per order**: partial unique index on `offers(order_id)`
  WHERE status='PENDING'.

Indexes:
- `idx_orders_ready_unassigned(created_at) WHERE status='READY' AND rider_id IS NULL` — dispatcher FIFO scan.
- `idx_orders_rider(rider_id) WHERE rider_id IS NOT NULL` — rider lookup.

---

## 2. Order state machine

Exactly as in the brief: `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`,
plus terminal `CANCELLED`.

| From | → | To | Trigger (guard) | Who |
|---|---|---|---|---|
| PLACED | → | ACCEPTED | payment webhook succeeded (M6) + restaurant accepts | restaurant |
| ACCEPTED | → | READY | food ready | restaurant |
| READY | → | READY | dispatcher offers → rider accepts within 30s TTL; sets rider_id only,
status stays READY | dispatcher / rider |
| READY | → | PICKED_UP | rider marks pickup | rider |
| PICKED_UP | → | DELIVERED | rider marks drop-off | rider |
| PLACED / ACCEPTED / READY | → | CANCELLED | customer cancels (not yet picked up) | customer |

`CANCELLED` and `DELIVERED` are terminal — no transitions out.

PLACED → ACCEPTED requires the payment webhook to have succeeded first (M6);
payment is checked at this transition, not repeated before DELIVERED.

After `PICKED_UP`, cancellation goes through support (fee is a support
decision; the brief is silent, see §7).

---

## 3. Dispatch flow (never inside an HTTP request)

HTTP never runs dispatch logic. `/api/orders` only records intent (PLACED
order); `/api/orders/{id}/status` lets the restaurant move it to READY. When an
order becomes READY it is published to Redis Stream `dispatch:orders`
(payload `{orderId, restaurantId, dropLat, dropLng}`) strictly after the DB
commit, so a crash never leaves a stream entry with no matching order row.

`DispatchScheduler` (`@Scheduled`, app JVM thread) drives all offer work off
the request threads:

1. **Drain** — the scheduler reads `dispatch:orders` via consumer group
   `dispatch:workers` (manual ack). Each entry is acknowledged only after it
   has been offered; a failure leaves it unacked for redelivery, and entries
   idle over `dispatch.claim-idle-seconds` are reclaimed with XPENDING + XCLAIM.
   Entries for orders that no longer exist are acknowledged and dropped so a
   deleted order cannot leave a poison message.
2. **Offer** — `offerOrder` locks the order row (`SELECT ... FOR UPDATE`), refuses
   anything not READY with `rider_id IS NULL`, refuses an order that already has
   a PENDING offer, radius-searches nearby ONLINE riders via Redis GEO around the
   pickup location, then — under each candidate rider's row lock — counts pending
   unexpired offers plus the rider's READY/PICKED_UP orders against `capacity`.
   The first rider with spare capacity gets an `offers` row (PENDING,
   `expires_at = now() + 30s`, `round`), and its expiry is recorded in the Redis
   ZSet `disp:expiry`.
3. **Retry / round bump** — if no rider could take the order this round, the order
   is deferred into the ZSet `disp:retry` (backoff) and retried off-request by
   `retryDeferred`; if every online nearby rider was already offered, the order's
   `dispatch_round` is bumped so the next sweep re-offers from a clean set.
4. **Accept** — `POST /api/riders/{id}/offers/{offerId}/accept` conditionally flips
   the offer `PENDING → ACCEPTED` (guarded by `expires_at > now()`), then sets
   `orders.rider_id` (status stays READY — no READY→ACCEPTED transition) under
   `status='READY' AND rider_id IS NULL`. The expiry entry is cleared from Redis.
   A late accept (`expires_at <= now()`) matches 0 rows → 409 `OFFER_EXPIRED` /
   `LATE_ACCEPT`; a double accept returns `ORDER_ALREADY_ASSIGNED`.
5. **Offer timeout (30s)** — `OfferExpirySweeper` sweeps `disp:expiry`, flips
   lapsed PENDING offers to EXPIRED and re-offers the order to the next rider
   (the lapsed rider stays out of this round). The order is already READY with
   `rider_id IS NULL`, so it is simply re-offered.
6. **Late accept** — the accept's conditional UPDATE matches 0 rows → HTTP 409
   `OFFER_EXPIRED` / `LATE_ACCEPT`; the order stays READY and goes to the next
   rider.

### Crash recovery

- Offer state lives in PostgreSQL (`offers` + `orders`) plus the Redis Stream,
  not in JVM memory.
- On startup (and whenever the consumer group is missing — NOGROUP, e.g. after
  Redis data loss) `DispatchScheduler` runs one-time recovery:
  expire stale PENDING offers, rebuild the `disp:expiry` ZSet from Postgres,
  then re-queue every READY order without a rider or pending offer onto
  `dispatch:orders`. Not a periodic poll.
- Assumption (§7): one app instance runs the scheduled dispatcher.

---

## 4. Rider locations (scale)

Every rider location ping (`POST /api/riders/{id}/location`, every 5s) does
exactly two Redis commands — **zero PostgreSQL writes**:

- `GEOADD rider:locations <lon> <lat> <id>` — O(log N), current position (radius search).
- `ZADD rider:last-seen <epoch-seconds> <id>` — last-seen score for offline detection.

Riders silent for 60s go offline: `rider:last-seen` older than now()-60s → OFFLINE,
checked at read time (`RiderLocationService.isOnline`); offline riders receive
no offers. The `riders.last_seen_at` column exists but is not written by any
ping path, and `riders.status` (OFFLINE/ONLINE/BUSY) is not updated
by pings either.

`riders_last_location` (crash-recovery snapshot) is a reserved table with no
code path writing it — Redis GEO is the live store.

Write amplification: N pings/s = 2N Redis commands and ~0 Postgres writes per
ping; Postgres write cost is independent of ping frequency.

---

## 5. Live tracking (SSE) with ETA

`GET /api/orders/{id}/track` opens an SSE channel. It streams the assigned
rider's latest position from Redis GEO plus order status, and an ETA that
updates as the rider moves. ETA is computed from haversine distance/speed,
never invented; if the rider never pinged, ETA and position are absent rather
than invented.

---

## 6. Payments

Mock provider posts `POST /api/payments/webhook` with body
`{"id","type":"payment.succeeded","data":{"order_id","amount"}}` and header
`X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(whsec_aiopen_r2_test, "<t>.<raw body>")>`.

- Verify the HMAC signature; reject forged webhooks (401).
- Replay protection: reject duplicate `id` (idempotent processing — store
  processed webhook ids).
- Only mark the order payable / advance toward DELIVERED after payment succeeds.
- Idempotent: redelivery of the same webhook id does not double-count.

Order creation is idempotent via the `Idempotency-Key` header
(`orders.idempotency_key UNIQUE`).

---

## 7. AI support

`POST /api/support/ask` answers "where is my order?" and "why is it late?" from
real order data through tool calls (DB lookups of order/status/rider location),
never inventing a status. Also classifies delay reasons for ops.

---

## 8. Packaging

One JAR (`com.rideapp:ride-app`), feature packages under `com.rideapp`:
`common` (error envelope, global handler, trace filter), `auth`,
`order`, `rider`, `dispatch`, `tracking`, `payment`, `support`, `eval`.
No shared in-memory state between features — features talk through the DB
(source of truth) and Redis (locations + streams).

---

## 9. Assumptions where the brief is silent

| # | Assumption |
|---|---|
| A1 | Offer TTL default 30 s (`OFFER_TTL_SECONDS`, configurable). |
| A2 | Default rider capacity = 2 (mirrors eval hook `rider_capacity: 2`), configurable per rider row. |
| A3 | Only riders seen on Redis `rider:last-seen` within 60s (`RiderLocationService.isOnline`) receive offers; the `riders.status` column is not the online signal. |
| A4 | UUID primary keys (`pgcrypto.gen_random_uuid()`); extension enabled in V1. |
| A5 | One app instance runs the scheduled dispatcher (single deployable replica; no leader election). |
| A6 | Offers live in the `offers` table; order status has no OFFERED state (order stays READY while an offer is pending). |
| A7 | `total` is NUMERIC (decimal); examples use integer cents but the column accepts decimals. |
| A8 | JWT `JWT_SECRET` default insecure local-only; production must set via env. M1 auth is implemented (register/login/JWT/role checks); admin is seeded from `ADMIN_EMAIL`/`ADMIN_PASSWORD` env vars, public registration cannot create an admin. |
| A11 | Eval actors hook enabled via `eval.hooks-enabled` (`EVAL_HOOKS_ENABLED=true`); returns signed JWT per actor so tests can call protected endpoints. |
| A9 | Webhook secret for tests is `whsec_aiopen_r2_test`, set via env on deployment. |
| A10 | Eval actors hook and rider-offers/payments-webhook test hooks are enabled via env flag on deployment. |
| A11 | Render/Neon free tier: Hikari `minimum-idle=0` so an idle app holds no Postgres connection (Neon compute hours are billed by active time). `/health` never touches Postgres. |
| A12 | Schedulers must not poll Postgres when there is no work (offer sweeper, re-dispatch, location sweeper only act on Redis/signaled pending work). |
| A13 | Container runs in 512 MB RAM: JVM `-Xmx256m` + Serial GC; Hikari `max-pool-size=5`. |
