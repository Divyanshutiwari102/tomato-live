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
  active_orders INT DEFAULT 0 CHECK (>= 0),
  reserved_orders INT DEFAULT 0 CHECK (>= 0),
  CONSTRAINT riders_capacity_not_exceeded CHECK (reserved_orders + active_orders <= capacity),
  status OFFLINE|ONLINE|BUSY DEFAULT OFFLINE,
  last_seen_at TIMESTAMPTZ,                       -- 60s offline detection
  version BIGINT DEFAULT 0,
  updated_at TIMESTAMPTZ
)

orders (
  id UUID PK DEFAULT gen_random_uuid(),
  customer_id UUID -> app_users(id) NOT NULL,
  restaurant_id UUID -> app_users(id),
  rider_id UUID -> app_users(id)  (NULL while unassigned: one order, one rider),
  status PLACED|ACCEPTED|READY|PICKED_UP|DELIVERED|CANCELLED,
  total INTEGER NOT NULL DEFAULT 0,               -- cents; order JSON includes id, status, total
  idempotency_key TEXT UNIQUE,                     -- Idempotency-Key header
  version BIGINT DEFAULT 0,
  created_at, updated_at TIMESTAMPTZ
)

offers (
  offer_id UUID PK DEFAULT gen_random_uuid(),     -- offer_id per brief
  order_id UUID -> orders(id) NOT NULL,
  rider_id UUID -> app_users(id) NOT NULL,
  offered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at TIMESTAMPTZ NOT NULL,                -- expiry per brief (TTL default 30s)
  status PENDING|ACCEPTED|EXPIRED|DECLINED DEFAULT PENDING,
  UNIQUE (order_id) WHERE status = 'PENDING'      -- one pending offer per order
)

riders_last_location (crash-recovery snapshot only, lazy off-request write)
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
- **Rider capacity**: `CHECK (reserved_orders + active_orders <= capacity)` on
  every `riders` row, plus the conditional reserve UPDATE. Several active orders
  per rider allowed — there is NO one-active-order unique index (deliberate).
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
| READY | → | ACCEPTED | dispatcher offers, rider accepts within 30s TTL | dispatcher / rider |
| ACCEPTED | → | PICKED_UP | rider marks pickup | rider |
| PICKED_UP | → | DELIVERED | rider marks drop-off | rider |
| PLACED/ACCEPTED/READY | → | CANCELLED | customer cancels (not yet picked up) | customer |

`CANCELLED` and `DELIVERED` are terminal — no transitions out.

PLACED → ACCEPTED requires the payment webhook to have succeeded first (M6);
payment is checked at this transition, not repeated before DELIVERED.

After `PICKED_UP`, cancellation goes through support (fee is a support
decision; the brief is silent, see §7).

---

## 3. Dispatch flow (never inside an HTTP request)

HTTP never runs dispatch logic. `/api/orders` only records intent (PLACED
order); `/api/orders/{id}/status` lets the restaurant move it to READY. The
offer work happens in `DispatchScheduler` (`@Scheduled`) and the Redis Streams
consumer on app JVM threads.

1. **Pick** — scheduler scans `orders WHERE status='READY' AND rider_id IS NULL
   ORDER BY created_at` (FIFO).
2. **Radius search** — nearest available ONLINE rider via Redis GEO
   (`GEORADIUS / GEOSEARCH`) around the order's pickup location.
3. **Capacity check** — per candidate rider:
   `UPDATE riders SET reserved_orders=reserved_orders+1 WHERE id=? AND
   reserved_orders + active_orders < capacity`. If 0 rows updated, rider is
   full — try the next nearest rider.
4. **Offer** — insert an `offers` row (PENDING, `expires_at = now() + 30s`) and
   append `{orderId, riderId, offeredAt, ttl}` to Redis Stream
   `dispatch:offers` in consumer group `dispatchers`, **only after the DB
   commit** (onSuccess / transaction synchronization), so a crash never leaves
   a stream offer with no DB row.
5. **Accept** — rider posts accept → conditional UPDATE flipping the order
   `READY → ACCEPTED` and setting `rider_id`, guarded by `rider_id IS NULL`
   and `expires_at > now()`; then `riders: reserved_orders-1,
   active_orders+1`; stream entry XACK'd, offer status → ACCEPTED.
6. **Offer timeout (30s)** — sweeper flips expired PENDING offers to EXPIRED and
   returns the order to READY (rider_id stays NULL) so it is re-offered to the
   next rider.
7. **Late accept** — if `expires_at <= now()` the accept conditional UPDATE
   matches 0 rows → HTTP 409 `OFFER_EXPIRED` / `LATE_ACCEPT`; the order is
   already back in READY (or swept) and goes to the next rider.

### Crash recovery

- Offer state lives in PostgreSQL (`offers` + `orders`) plus the Redis Stream,
  not in JVM memory.
- On restart, pending unacked stream entries are reclaimed with `XAUTOCLAIM`
  after the visibility timeout and re-offered.
- Orders stuck with a PENDING expired offer across a crash are swept back to
  READY by the periodic sweeper (idempotent conditional UPDATE).
- Assumption (§7): one app instance runs the scheduled dispatcher.

---

## 4. Rider locations (scale)

Every rider location ping (`POST /api/riders/{id}/location`, every 5s) does
exactly two Redis commands — **zero PostgreSQL writes**:

- `GEOADD rider:locations <lon> <lat> <id>` — O(log N), current position.
- `XADD rider:locations:<id> * ... MAXLEN ~1000` — O(1) amortised history.

Riders silent for 60s go offline: `last_seen_at` older than now()-60s → status
OFFLINE (sweeper or read-time check); offline riders receive no offers.

PostgreSQL is amortised: a background flusher (off-request) batch-upserts the
latest position per rider into `riders_last_location`.

Write amplification: N pings/s = 2N Redis commands and ~0 Postgres writes per
ping; Postgres write cost is independent of ping frequency.

---

## 5. Live tracking (SSE) with ETA

`GET /api/orders/{id}/track` opens an SSE channel (WebSocket alternative
documented in README). It streams the assigned rider's latest position from
Redis GEO (fall back to `riders_last_location`) plus order status, and an ETA
that updates as the rider moves. ETA is computed from distance/speed, never
invented.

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
| A3 | Only riders with `status='ONLINE'` receive offers. |
| A4 | UUID primary keys (`pgcrypto.gen_random_uuid()`); extension enabled in V1. |
| A5 | One app instance runs the scheduled dispatcher (single deployable replica; no leader election). |
| A6 | Offers live in the `offers` table; order status has no OFFERED state (order stays READY while an offer is pending). |
| A7 | `total` stored in cents. |
| A8 | JWT `JWT_SECRET` default insecure local-only; production must set via env. M1 auth is implemented (register/login/JWT/role checks); admin is seeded from `ADMIN_EMAIL`/`ADMIN_PASSWORD` env vars, public registration cannot create an admin. |
| A11 | Eval actors hook enabled via `eval.hooks-enabled` (`EVAL_HOOKS_ENABLED=true`); returns signed JWT per actor so tests can call protected endpoints. |
| A9 | Webhook secret for tests is `whsec_aiopen_r2_test`, set via env on deployment. |
| A10 | Eval actors hook and rider-offers/payments-webhook test hooks are enabled via env flag on deployment. |
| A11 | Render/Neon free tier: Hikari `minimum-idle=0` so an idle app holds no Postgres connection (Neon compute hours are billed by active time). `/health` never touches Postgres. |
| A12 | Schedulers must not poll Postgres when there is no work (offer sweeper, re-dispatch, location sweeper only act on Redis/signaled pending work). |
| A13 | Container runs in 512 MB RAM: JVM `-Xmx256m` + Serial GC; Hikari `max-pool-size=5`. |
