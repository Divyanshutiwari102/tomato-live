# Architecture — ride-app (Tomato Live)

## Overview

One-deployable modular monolith (Java 21, Spring Boot 3.5.16) for order
dispatch, live tracking, and AI-assisted support. Packages by feature under
`com.rideapp`: `common`, `auth`, `order`, `rider`, `dispatch`, `tracking`,
`payment`, `support`, `eval`. PostgreSQL is the source of truth; Redis (GEO +
Streams) holds rider locations and the dispatch queue only.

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
| READY | ACCEPTED | dispatcher offers → rider accepts within 30s | dispatcher / rider |
| ACCEPTED | PICKED_UP | rider marks pickup | rider |
| PICKED_UP | DELIVERED | rider marks drop-off | rider |
| PLACED / ACCEPTED / READY | CANCELLED | customer cancels (before pickup; after pickup via support) | customer / support |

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
`LATE_ACCEPT`, `RATE_LIMITED`, `NOT_IMPLEMENTED`, `INTERNAL_ERROR`.

## Invariants (enforced in PostgreSQL, never in-memory locks)

1. **One order never has two riders.** `orders.rider_id` is a single nullable
   column; assignment is one conditional UPDATE:

   ```sql
   UPDATE orders SET rider_id=?, status='ACCEPTED'
   WHERE id=? AND status='READY' AND rider_id IS NULL
   ```

   The DB row lock + `WHERE` clause serializes concurrent accepts.

2. **A rider's reserved + active orders never exceed capacity.** Pending
   unexpired offers plus orders in `READY`/`PICKED_UP` are counted under the
   rider row lock (`SELECT ... FOR UPDATE`) and compared against capacity; a
   `CHECK (reserved_orders + active_orders <= capacity)` on `riders` is the
   backstop. Several active orders per rider are allowed — there is no
   one-active-order unique index, per the brief.

3. **Dispatch never runs inside an HTTP request.** HTTP endpoints only record
   intent. Offers run in `DispatchScheduler` (`@Scheduled`, app JVM threads)
   and the Redis Streams consumer. Idle app does not poll Postgres.

## Dispatch

`DispatchScheduler` drains the Redis Stream `dispatch:orders` with a consumer
group and **manual ack**: an entry is acknowledged only after it has been
offered; a failure leaves it unacked for redelivery or `XCLAIM` reclamation
after `dispatch.claim-idle-seconds`. `DispatchService.offerOrder` locks the
order row, checks no other PENDING offer exists, radius-searches online
nearby riders via Redis GEO, checks rider capacity, then — inside the same
PostgreSQL transaction — inserts the `offers` row (`offer_id`, `expires_at`,
TTL = `offer.ttl-seconds`, default 30s) and appends to the stream **after the
DB commit** semantics (the offer row is committed before the stream entry is
consumable).

Offer expiry: `OfferExpirySweeper` marks lapsed PENDING offers EXPIRED and
re-offers the order to the next rider; the scheduler rolls the dispatch round
when every online nearby rider was already offered. `XAUTOCLAIM`-style
reclamation plus the startup recovery (`recoverAfterRedisDataLoss`: expire
stale PENDING offers, rebuild the Redis expiry set from Postgres, re-queue
READY orders without a rider or pending offer) handles crashes and Redis data
loss.

**Observer bug guard:** stream entries for orders that no longer exist are
acknowledged and dropped — a deleted order cannot leave a poison message that
is redelivered forever.

Accept is another conditional UPDATE (`offers` must be PENDING and not
expired; `orders` must be READY with `rider_id IS NULL`), so a late accept
returns 409 (`OFFER_EXPIRED`/`LATE_ACCEPT`) and a double accept returns
`ORDER_ALREADY_ASSIGNED`.

## Tracking

`POST /api/riders/{id}/location` writes the position to Redis GEO (+ last-seen)
only — never Postgres per ping. A rider silent longer than 60s is offline.
`GET /api/orders/{id}/track` is an SSE stream publishing status, rider position
and ETA (haversine estimate from the rider's last ping to the drop-off,
refreshed on every ping via `TrackingService.onRiderPing`).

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

Admins asking "why is it late?" additionally get a delay reason classified from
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

> Submission rules: the public repo contains `README.md` and
> `ARCHITECTURE.md`; the deployed live link must work without the author and
> stay up until **31 Jan 2027**. Keep these rules visible in `CLAUDE.md` and
> `docs/DESIGN.md`.
