# DESIGN.md — ride-app dispatch monolith

Audience: the 20-minute walkthrough. Every design choice below maps to code or
migrations in the repo. Where the brief is silent, the assumption is listed
explicitly in §6.

## 1. Database schema (Flyway migration `db/migration/V1__init.sql`)

PostgreSQL is the source of truth. Redis holds rider locations (GEO) and the
dispatch queue (Streams) only — neither is a source of truth.

```sql
app_users (id UUID PK, email UNIQUE, role CUSTOMER|RIDER, password_hash, created_at)

riders (
  id UUID PK -> app_users(id),
  capacity INT DEFAULT 3 CHECK (capacity > 0),
  active_orders INT DEFAULT 0 CHECK (active_orders >= 0),
  reserved_orders INT DEFAULT 0 CHECK (reserved_orders >= 0),
  CONSTRAINT riders_capacity_not_exceeded CHECK (reserved_orders + active_orders <= capacity),
  status OFFLINE|ONLINE|BUSY,
  version BIGINT DEFAULT 0, updated_at
)

orders (
  id UUID PK DEFAULT gen_random_uuid(),          -- pgcrypto extension
  customer_id UUID -> app_users(id),
  rider_id UUID -> app_users(id)  (NULL while unassigned),
  status CREATED|OFFERED|ACCEPTED|PICKED_UP|DROPPED|COMPLETED|CANCELLED,
  offered_at TIMESTAMPTZ,
  version BIGINT DEFAULT 0, created_at, updated_at
)
```

Constraints that encode the invariants:

- **One order, one rider**: `rider_id` is one nullable column; the only writer
  is `UPDATE ... SET rider_id=? WHERE status='OFFERED' AND rider_id=?` (the
  rider the offer was made to) or `... WHERE status='CREATED' AND rider_id IS
  NULL`. Two riders can never win because the row lock serializes the update
  and the `WHERE` clause fails for the loser.
- **Rider capacity**: `CHECK (reserved_orders + active_orders <= capacity)` on
  every `riders` row, plus the conditional `UPDATE ... WHERE reserved_orders +
  active_orders < capacity` in dispatch.
- **No rider on two active orders simultaneously**: partial unique index
  `idx_one_active_order_per_rider ON orders(rider_id) WHERE status IN
  ('ACCEPTED','PICKED_UP','DROPPED')`.

Indexes: `idx_orders_status_created(status, created_at)` for the dispatcher's
FIFO scan; `idx_orders_rider` for rider lookup.

## 2. Order state machine

States: `CREATED → OFFERED → ACCEPTED → PICKED_UP → DROPPED → COMPLETED`, plus
terminal `CANCELLED`.

| From | Trigger (guard in SQL) | To | Who |
|---|---|---|---|
| CREATED | dispatcher offers, capacity available | OFFERED | dispatcher |
| OFFERED | rider accept, `offered_at + ttl > now()` | ACCEPTED | rider |
| OFFERED | rider declines / lapses | CREATED (rider_id cleared) | rider / sweeper |
| ACCEPTED | rider marks arrival | PICKED_UP | rider |
| PICKED_UP | rider marks drop-off | DROPPED | rider |
| DROPPED | system confirms payment | COMPLETED | system |
| CREATED/OFFERED | customer cancels | CANCELLED | customer |
| OFFERED | offer TTL expires | CREATED | sweeper |

**Cancellation rules**
- Customer may cancel while `CREATED` or `OFFERED` → order becomes `CANCELLED`
  (terminal), capacity reservation released.
- After `ACCEPTED`, cancellation goes through support (ticket created; any fee
  is a support decision — the brief is silent, see §6).
- Rider may decline an `OFFERED` offer → order returns to `CREATED` and is
  re-dispatched to the next eligible rider.
- `COMPLETED` and `CANCELLED` are terminal — no transitions out.

## 3. Dispatch flow (never inside an HTTP request)

HTTP never runs dispatch logic. `/api/dispatch/trigger` only records intent;
the work happens in `DispatchScheduler` (`@Scheduled`) and the Redis Streams
consumer on app JVM threads.

1. **Pick** — scheduler scans `orders WHERE status='CREATED' ORDER BY
   created_at` (FIFO).
2. **Capacity check** — for each eligible online rider:
   `UPDATE riders SET reserved_orders=reserved_orders+1 WHERE id=? AND
   reserved_orders + active_orders < capacity`. If 0 rows updated, rider is
   full — try the next rider.
3. **Offer** — `UPDATE orders SET status='OFFERED', rider_id=?, offered_at=now()
   WHERE id=? AND status='CREATED' AND rider_id IS NULL`. One offer at a time
   per order (the `WHERE` makes it atomic). On success, append an offer event
   `{orderId, riderId, offeredAt, ttl}` to Redis Stream `dispatch:offers` in
   consumer group `dispatchers`, and start the offer TTL clock.
4. **Accept** — rider posts accept → `UPDATE orders SET status='ACCEPTED' WHERE
   id=? AND status='OFFERED' AND rider_id=? AND offered_at + ttl > now()`;
   then `riders: reserved_orders-1, active_orders+1`. Stream entry is
   acknowledged (XACK).
5. **Offer timeout** — a sweeper (another `@Scheduled` job) flips `OFFERED`
   orders older than TTL back to `CREATED` (`rider_id = NULL`) so the next
   scheduler cycle re-offers them.
6. **Late accept** — if `offered_at + ttl <= now()` the accept update matches
   0 rows → HTTP 409 `OFFER_EXPIRED`; the order is already back in `CREATED`
   (or will be swept) and goes to the next rider. An accept for a different
   rider or non-`OFFERED` order also matches 0 rows → 409.

**Crash recovery (dispatch survives restarts)**
- Offer state lives in the Redis Stream + `orders` table, not in JVM memory.
- On restart, pending unacked stream entries are reclaimed with `XAUTOCLAIM`
  after the visibility timeout and re-offered.
- Orders stuck in `OFFERED` across a crash are swept back to `CREATED` by the
  periodic sweeper (idempotent: the conditional UPDATE is a no-op if another
  instance already moved the row).
- Assumption (§6): one app instance runs the scheduled dispatcher.

## 4. How location writes scale

Every rider location ping (`POST /api/riders/{id}/location`) does exactly two
Redis commands — **zero PostgreSQL writes**:

- `GEOADD rider:locations <lon> <lat> <id>` — O(log N), current position.
- `XADD rider:locations:<id> * ... MAXLEN ~ 1000` — O(1) amortised, location
  history for replay.

PostgreSQL is amortised: a background flusher (every 30s, off-request) reads
the latest position per rider and batch-upserts `riders_last_location`.

- Tracking `GET /api/tracking/orders/{id}` reads Redis first (sub-millisecond),
  falls back to the Postgres snapshot.
- Write amplification: N pings/s = 2N Redis commands and ~0 Postgres writes per
  ping; Postgres write cost is independent of ping frequency.

## 5. Packaging

One JAR (`com.rideapp:ride-app`), feature packages under `com.rideapp`:
`common` (error envelope, global handler, trace filter), `auth`, `order`,
`rider`, `dispatch`, `tracking`, `payment`, `support`, `eval`. No shared
in-memory state between features — features talk through the DB (source of
truth) and Redis (locations + streams).

## 6. Assumptions where the brief is silent

| # | Assumption |
|---|---|
| A1 | Offer TTL default 30 s (`OFFER_TTL_SECONDS`, configurable). |
| A2 | Orders are offered to **one eligible rider at a time** (FIFO by `created_at`), not broadcast to all riders. Lapsed offers go to the next rider. |
| A3 | Default rider capacity = 3; configurable per rider row. |
| A4 | Only riders with `status='ONLINE'` receive offers. |
| A5 | UUID primary keys (`pgcrypto.gen_random_uuid()`); extension enabled in V1. |
| A6 | One app instance runs the scheduled dispatcher (single deployable replica; no leader election). |
| A7 | Tracking is poll-based `GET` (no SSE/WebSocket yet). |
| A8 | Post-acceptance cancellation flow (fees, support) is undefined → stubbed tickets, no money moved. |
| A9 | JWT `JWT_SECRET` default is insecure local-only; production must set it via env. |
| A10 | Payment provider not integrated — `payment` package is a skeleton stub. |
