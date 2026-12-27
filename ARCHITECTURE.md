# Architecture — ride-app (Tomato Live)

## Overview

One-deployable modular monolith (Java 21, Spring Boot 3.5.16) for order
dispatch, live tracking, and AI-assisted support. Packages by feature under
`com.rideapp`: `common`, `auth`, `order`, `rider`, `dispatch`, `tracking`,
`payment`, `support`, `eval`. PostgreSQL is the source of truth; Redis (GEO +
Streams) holds rider locations and the dispatch queue only.

## Diagram

```mermaid
flowchart LR
  C[Customer] -->|orders, support| API
  R[Restaurant] -->|status| API
  D[Rider] -->|location, accept| API
  P[Payment provider] -->|signed webhook| API
  subgraph APP[Spring Boot app]
    API[REST API]
    W[Dispatch worker]
    S[SSE tracking]
  end
  API --> PG[(PostgreSQL)]
  API -->|locations, stream| RD[(Redis)]
  RD --> W
  W --> PG
  API --> S
  S -->|live events| C
  API -->|support| G[Gemini API]
```

## Data model

```mermaid
erDiagram
  app_users ||--o| riders : "is a"
  app_users ||--o| restaurants : "is a"
  app_users ||--o{ orders : "places"
  orders ||--o{ offers : "has"
  app_users ||--o{ offers : "receives"
  orders ||--o{ payment_events : "paid by"
  orders {
    uuid id
    uuid customer_id
    uuid restaurant_id
    uuid rider_id
    text status
    numeric total
    bool paid
    text idempotency_key
  }
  offers {
    uuid offer_id
    uuid order_id
    uuid rider_id
    text status
    timestamptz expires_at
    int round
  }
  riders {
    uuid id
    int capacity
  }
  payment_events {
    text event_id
    uuid order_id
    numeric amount
  }
```

## Trade-offs

| Choice | Why | Cost |
|---|---|---|
| Row locks in PostgreSQL, not Redis locks | One source of truth; the lock and the write commit together | Dispatch load lands on the database |
| Count capacity on demand, no counters | Counters drifted when not released | Extra query on every offer and accept |
| Redis for locations | Cheap, fast writes and radius search | Positions are lost if Redis restarts, until the next ping |
| Redis Streams queue | Already running Redis; supports ack and retry | Needs rebuild from PostgreSQL after data loss |
| SSE, not WebSocket | Updates only go server to client | No client messages on the stream |
| Single deployable | Simple to run on a free tier | Cannot scale parts separately |

## Roles

Four JWT roles (M1): **customer, restaurant, rider, admin**.
`app_users.role` is CHECK-constrained to `('CUSTOMER','RESTAURANT','RIDER','ADMIN')`.
Auth endpoints: `POST /api/auth/register` (public, never admin), `POST /api/auth/login`,
`GET /api/auth/me`, `GET /api/auth/admin/me` (admin only). Register/login issue
JWTs carrying `ROLE_*` authorities.

## Order state machine (exactly as in brief)

`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, plus terminal `CANCELLED`.

| From | To | Trigger / guard | Who |
|---|---|---|---|
| PLACED | ACCEPTED | restaurant accepts, only after payment succeeds | restaurant |
| ACCEPTED | READY | food ready | restaurant |
| READY | READY | rider accepts an offer within 30s; only `rider_id` is set | rider |
| READY | PICKED_UP | assigned rider marks pickup | rider |
| PICKED_UP | DELIVERED | assigned rider marks drop-off | rider |
| PLACED / ACCEPTED / READY | CANCELLED | owning customer cancels | customer |

`CANCELLED` and `DELIVERED` are terminal.

## Endpoints

| Method | Path | Notes |
|---|---|---|
| POST | `/api/auth/register` | public; issues JWT |
| POST | `/api/auth/login` | public; issues JWT |
| GET | `/api/auth/me` | any authenticated role |
| GET | `/api/auth/admin/me` | ADMIN only |
| POST | `/api/orders` | customer; `Idempotency-Key` header; creates PLACED |
| POST | `/api/orders/{id}/status` | role-/state-gated transition |
| GET | `/api/orders/{id}` | participant or admin |
| POST | `/api/riders/{id}/location` | rider; Redis GEO write only |
| POST | `/api/riders/{id}/offers/{offerId}/accept` | rider; 30s offer TTL |
| GET | `/api/riders/{id}/offers` | rider; pending offers |
| GET | `/api/orders/{id}/track` | SSE: status, rider position, ETA |
| POST | `/api/payments/webhook` | HMAC-SHA256 signature + replay protection |
| POST | `/api/support/ask` | LLM tool calls + template fallback |
| GET | `/api/support/delays` | admin; active orders with delay reason |
| POST | `/api/eval/actors` | test hook; `EVAL_HOOKS_ENABLED=true` |
| GET | `/health` | never touches Postgres |
| GET | `/docs` | springdoc UI |

Every error answers the standard envelope with an echoed `X-Trace-Id`:

```json
{
  "timestamp": "2026-12-26T12:00:00Z",
  "status": 400,
  "error": { "code": "...", "message": "...", "traceId": "..." }
}
```

`error.code` values: `VALIDATION_FAILED`, `MISSING_PARAMETER`,
`RESOURCE_NOT_FOUND`, `INVALID_CREDENTIALS`, `TOKEN_INVALID`, `FORBIDDEN`,
`ORDER_ALREADY_ASSIGNED`, `RIDER_CAPACITY_EXCEEDED`, `OFFER_EXPIRED`,
`LATE_ACCEPT`, `RATE_LIMITED`, `NOT_IMPLEMENTED`, `INTERNAL_ERROR`,`INVALID_TRANSITION`, `IDEMPOTENCY_CONFLICT`.

## Invariants (enforced in PostgreSQL, never in-memory locks)

1. **One order never has two riders.** `orders.rider_id` is a single nullable
   column; assigning an offer sets `rider_id` only — the order status stays
   READY (no READY→ACCEPTED transition):

   ```sql
   UPDATE orders SET rider_id=?
   WHERE id=? AND status='READY' AND rider_id IS NULL
   ```

   Accepting an offer sets `rider_id` only — the order status stays READY (no
   READY→ACCEPTED transition; the rider moves it READY → PICKED_UP). The DB
   row lock + `WHERE` clause serializes concurrent accepts.

2. **A rider's reserved + active orders never exceed capacity.** There are no
   `reserved_orders` / `active_orders` counter columns (dropped in Flyway V5).
   Capacity is counted on demand under `SELECT ... FOR UPDATE` on the rider row:
   pending unexpired offers plus orders in `READY`/`PICKED_UP` must be `<
   capacity`. Several active orders per rider are allowed — there is no
   one-active-order unique index, per the brief.

3. **Dispatch never runs inside an HTTP request.** HTTP endpoints only record
   intent. Offers run in `DispatchScheduler` (`@Scheduled`, app JVM threads)
   and the Redis Streams consumer. Idle app does not poll Postgres.

## Dispatch

`DispatchScheduler` drains Redis Stream `dispatch:orders` (consumer group
`dispatch:workers`, manual ack) on app JVM threads — never inside an HTTP
request. When an order reaches READY, `OrderService` publishes
`{orderId, restaurantId, dropLat, dropLng}` to `dispatch:orders` strictly after
the DB commit. The scheduler's drain acknowledges an entry only after it has
been offered; failures stay unacked for XPENDING + XCLAIM reclamation after
`dispatch.claim-idle-seconds`, and entries for orders that no longer exist are
acknowledged and dropped so they can't become poison messages.

`DispatchService.offerOrder` locks the order row (`SELECT ... FOR UPDATE`),
refuses anything not READY with `rider_id IS NULL`, refuses an order that
already has a PENDING offer, radius-searches nearby ONLINE riders via Redis GEO
around the pickup location, then — under each candidate rider's row lock —
counts pending unexpired offers plus the rider's READY/PICKED_UP orders against
`capacity`. The first rider with spare capacity gets an `offers` row (PENDING,
`expires_at = now() + 30s`, `offer.ttl-seconds` default 30s) and its expiry is
recorded in the Redis ZSet `disp:expiry`. If no rider can take the order this
round it is deferred to the ZSet `disp:retry` (backed off by `retryDeferred`)
or the order's `dispatch_round` is bumped so the next sweep re-offers from a
clean set.

Offer expiry: `OfferExpirySweeper` sweeps `disp:expiry`, flips lapsed PENDING
offers to EXPIRED and re-offers the order to the next rider (the lapsed rider
stays out of this round). The scheduler rolls the dispatch round when every
online nearby rider was already offered. Startup/NOGROUP recovery
(`recoverAfterRedisDataLoss`: expire stale PENDING offers, rebuild `disp:expiry`
from Postgres, re-queue READY orders without a rider or pending offer) handles
crashes and Redis data loss — no periodic Postgres polling.

Accept is another conditional UPDATE (`offers` must be PENDING and not expired;
`orders` must be READY with `rider_id IS NULL`), so a late accept returns 409
(`OFFER_EXPIRED`/`LATE_ACCEPT`) and a double accept returns
`ORDER_ALREADY_ASSIGNED`. Accepting sets `rider_id` only — the order stays
READY.

## Tracking

`POST /api/riders/{id}/location` writes the position to Redis GEO (+ last-seen)
only — never Postgres per ping. A rider silent longer than 60s is offline.
`GET /api/orders/{id}/track` is an SSE stream publishing status, rider position
and ETA, refreshed on every ping via `TrackingService.onRiderPing`. Before
pickup the ETA is rider → restaurant → drop; after pickup it is rider → drop
(straight-line distance at a fixed speed).

## How location writes scale

Each ping is two Redis writes (`GEOADD` and a last-seen sorted set) and no
Postgres write, so write cost does not grow the database. It does do one
Postgres **read** per ping, to find the rider's active orders for tracking. At
100 riders pinging every 5s that is about 20 reads per second. Next steps would
be to cache rider → active orders in Redis, skip the read when nobody is
subscribed, and partition location keys by city.

## Payments

`POST /api/payments/webhook` verifies `X-Signature: t=<unix seconds>,v1=<hex>` =
HMAC-SHA256(`whsec_aiopen_r2_test`, `<t>.<raw body>`), rejects replays by
webhook id, and is idempotent on `payment.succeeded`.

Order creation is idempotent via the `Idempotency-Key` header (body hash
comparison on repeat keys).

## AI support (M7)

`POST /api/support/ask` answers "where is my order?" and "why is it late?".
With `llm.api-key` set, `GeminiLlmClient` calls the Gemini REST API with native
function calling (`get_order`, `get_rider_position`), up to 3 rounds:

- The API key travels in the `x-goog-api-key` header (never the URL, never
  error messages).
- The model's content turn is appended unchanged — including thought /
  `thoughtSignature` parts — before each `functionResponse` turn.
- Tools read **only** the order already authorized for the request (and its
  rider); any ids the model chooses are ignored.
- Connect/read timeouts bound the call so a slow model never blocks a request
  thread.

Any failure or blank answer falls back to a deterministic template built from
the same real order snapshot, so the feature degrades gracefully without a
model key and never blocks context startup (`@ConditionalOnProperty`).

Customers and admins asking "why is it late?" get a delay reason classified from
real data: `stalled_before_pickup`, `stalled_en_route`, `rider_offline`,
`unassigned`, or none. `GET /api/support/delays` lists all active orders with
a delay reason for ops.

## Rate limiting

`RateLimitingFilter` (Redis fixed-window counter per path + client IP)
protects `/api/auth/register`, `/api/auth/login` and `/api/support/ask`.
Defaults: 60 requests per 60s window, fail-open if Redis is down; violations
return 429 in the standard error envelope with code `RATE_LIMITED` and a
`Retry-After` header. All configurable via `rate.limit.*`.

## Deployment

`docker compose` (Postgres 15, Redis 7, app on `8081`→`8080`). Eval hook is
enabled in compose (`EVAL_HOOKS_ENABLED=true`); off otherwise.
