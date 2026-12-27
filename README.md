# ride-app — Tomato Live (order dispatch + live tracking backend)

One-deployable Spring Boot monolith (Java 21) that takes food-delivery orders,
dispatches them to the nearest available rider, streams live tracking with ETA,
and answers support questions from real order data. Modular monolith, packages
by feature: `com.rideapp.{common, auth, order, rider, dispatch, tracking,
payment, support, eval}`.

**Live:** https://tomato-live-dol7.onrender.com (API docs: `/docs`, health: `/health`)

## Requirements

- Java 21 (Temurin), Maven 3.9.9
- Docker + Docker Compose (Postgres 15, Redis 7)

## Stack

| Layer | Choice | Version |
|---|---|---|
| Runtime | Java (Temurin) | 21 |
| Framework | Spring Boot | 3.5.16 |
| Build | Maven | 3.9.9 |
| Database (source of truth) | PostgreSQL | 15 (Flyway migrations) |
| Cache / queue | Redis | 7 (GEO + Streams) |
| Security | Spring Security + JWT | jjwt 0.12.7 |
| API docs | springdoc-openapi | UI at `/docs` |
| Validation | spring-boot-starter-validation | Jakarta Bean Validation 3 |

## Run locally

```bash
mvn -q verify                                    # build + integration tests (needs Docker)
docker compose up -d --build                     # postgres + redis + app
curl -i http://localhost:8081/health           # 200 (compose maps 8081 -> 8080)
curl -i http://localhost:8081/docs             # springdoc UI
```

## Configuration

| Env var / property | Default | Meaning |
|---|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | — | PostgreSQL connection |
| `REDIS_HOST`, `REDIS_PORT` | localhost, 6379 | Redis connection |
| `JWT_SECRET` | dev-insecure-secret-change-me-in-production | JWT signing secret |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | — | Bootstrap admin credentials |
| `EVAL_HOOKS_ENABLED` | false | `POST /api/eval/actors` test hook (on in docker compose) |
| `dispatch.enabled` | true | Offer scheduler + Redis stream consumer |
| `dispatch.radius-km` | 5 | Nearest-rider search radius (km) |
| `OFFER_TTL_SECONDS` | 30 | Offer accept window |
| `dispatch.claim-idle-seconds` | 30 | Unacked stream entry reclaim idle time |
| `dispatch.drain-interval-milliseconds` | 500 | Stream drain sweep |
| `dispatch.retry-sweep-interval-seconds` | 10 | Deferred order re-sweep |
| `LLM_API_KEY` | (unset) | Gemini key; unset ⇒ template-only support answers |
| `LLM_MODEL` | gemini-3.5-flash-lite | |
| `llm.base-url` | https://generativelanguage.googleapis.com/v1beta | |
| `rate.limit.enabled` | true | Redis fixed-window rate limiter |
| `RATE_LIMIT_REQUESTS_PER_WINDOW` | 60 | Requests per window per path + client IP |
| `rate.limit.window-seconds` | 60 | Window length |
| `rate.limit.paths` | /api/auth/register,/api/auth/login,/api/support/ask | Rate-limited paths |

## Roles

Four JWT roles: **customer, restaurant, rider, admin**. `app_users.role` is
CHECK-constrained to those four. Register/login issue JWTs; `/api/auth/me`
returns the caller; `/api/auth/admin/me` is admin-only.

## API contract

All errors return the standard envelope with an echoed `X-Trace-Id`:

```json
{
  "timestamp": "2026-12-26T12:00:00Z",
  "status": 400,
  "error": { "code": "VALIDATION_FAILED", "message": "...", "traceId": "..." }
}
```

### Auth

```
curl -i -X POST localhost:8081/api/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"email":"c@example.com","password":"pass123","role":"customer"}'
curl -i -X POST localhost:8081/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"c@example.com","password":"pass123"}'
```

The login/register responses include a bearer `token`; pass it as
`Authorization: Bearer <token>`. Rate limited (see `rate.limit.*` above).

### Orders (customer creates; restaurant transitions status)

```
curl -i -X POST localhost:8081/api/orders \
  -H 'Authorization: Bearer <cust-token>' \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: <unique-key>' \
  -d '{"restaurant_id":"...","drop_lat":12.97,"drop_lng":77.59,"items":[{"price":1500,"qty":1}]}'

curl -i -X POST localhost:8081/api/orders/<id>/status \
  -H 'Authorization: Bearer <rest-token>' \
  -H 'Content-Type: application/json' -d '{"status":"ACCEPTED"}'   # or READY
curl -i localhost:8081/api/orders/<id> -H 'Authorization: Bearer <token>'   # view
curl -i -X POST localhost:8081/api/orders/<id>/status \
  -H 'Authorization: Bearer <rider-token>' \
  -H 'Content-Type: application/json' -d '{"status":"PICKED_UP"}'   # or DELIVERED
```

Lifecycle: `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, terminal
`CANCELLED`. Transitions are role- and state-gated. Only the owning customer can
cancel, and only from PLACED, ACCEPTED or READY.

### Dispatch (offers, runs off the request threads)

```
curl -i localhost:8081/api/riders/<rider-id>/offers \
  -H 'Authorization: Bearer <rider-token>'            # pending offers
curl -i -X POST localhost:8081/api/riders/<id>/offers/<offerId>/accept \
  -H 'Authorization: Bearer <rider-token>'
```

When an order reaches READY the scheduler offers it to the nearest online
rider with spare capacity (Redis GEO radius search). The rider has 30s to
accept; a late accept returns 409.

### Tracking (SSE)

```
curl -N localhost:8081/api/orders/<id>/track \
  -H 'Authorization: Bearer <cust-token>'        # SSE: snapshot, status, location
curl -i -X POST localhost:8081/api/riders/<rider-id>/location \
  -H 'Authorization: Bearer <rider-token>' \
  -H 'Content-Type: application/json' -d '{"lat":12.97,"lng":77.59}'
```

Riders write location via `POST /api/riders/{id}/location` (Redis GEO only,
no Postgres write per ping); silent longer than 60s → offline. ETA is a
haversine estimate updated as the rider moves.

### Payments

```
curl -i -X POST localhost:8081/api/payments/webhook \
  -H 'X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret,"<t>.<raw body>")>' \
  -H 'Content-Type: application/json' \
  -d '{"id":"...","type":"payment.succeeded","data":{"order_id":"...","amount":...}}'
```

Webhook secret (test value from the brief): `whsec_aiopen_r2_test`. Timestamps
older than 5 minutes are rejected. A repeated event id changes nothing.

### AI support (M7)

```
curl -i -X POST localhost:8081/api/support/ask \
  -H 'Authorization: Bearer <token>' \
  -H 'Content-Type: application/json' \
  -d '{"question":"where is my order?","order_id":"..."}'
```

`/api/support/ask` answers from real order data via LLM tool calls
(`get_order` / `get_rider_position`); without an LLM key it uses a
deterministic template. `GET /api/support/delays` (admin) lists active orders
with a delay reason (`stalled_before_pickup`, `stalled_en_route`,
`rider_offline`, `unassigned`) for ops.

### Test hook

```
curl -i -X POST localhost:8081/api/eval/actors \
  -H 'Content-Type: application/json' \
  -d '{"riders":100,"restaurants":5,"customers":10,"near":{"lat":12.97,"lng":77.59},"rider_capacity":2}'
```

Returns actors with ids and signed JWTs. Requires `EVAL_HOOKS_ENABLED=true`
(on by default in `docker compose`).

## Design highlights (see ARCHITECTURE.md)

- **No double assignment:** order assignment is one conditional PostgreSQL
  `UPDATE ... SET rider_id=? WHERE id=? AND status='READY' AND rider_id IS NULL`
  under the row lock — no Java locks.
- **Rider capacity:** no counter columns (dropped in Flyway V5). Capacity is
  counted on demand under `SELECT ... FOR UPDATE` on the rider row: pending
  unexpired offers plus orders in `READY`/`PICKED_UP` must be `< capacity`;
  several active orders per rider are allowed (no one-active-order unique
  index, per brief).
- **Dispatch never runs inside an HTTP request:** HTTP records intent; the
  scheduler and Redis Streams consumer (off-request threads) drive offers.
- **Entries for orders that no longer exist are acknowledged and dropped**, so
  a deleted order can't leave a poison message that is redelivered forever.
- **Idle app does not poll Postgres:** schedulers act only when Redis/the DB
  signals pending work; `/health` never touches Postgres.
- **Rate limiting:** Redis fixed-window counters on register/login/support/ask;
  `429` in the standard error envelope; fail-open if Redis is down.

## Simulator

```
python scripts/simulate.py --base-url http://localhost:8081
```

## Environment file

Copy `.env.example` to see every variable. `docker compose` already sets local
values; the app itself reads real environment variables, not the file.

## Test logins (live)

| Role | Email | Password |
|---|---|---|
| customer | demo.customer@example.com | DemoPass123 |
| restaurant | demo.restaurant@example.com | DemoPass123 |
| rider | demo.rider@example.com | DemoPass123 |

Log in with `POST /api/auth/login`. A restaurant made through public
registration has no location, so its orders are not dispatched. For the full
dispatch flow use `POST /api/eval/actors`. Admin credentials are set by
environment variables and are not published.

## Feature status

| Item | Status |
|---|---|
| M1 Auth and roles | Done |
| M2 State machine, idempotent create | Done |
| M3 Rider locations, 60s offline | Done |
| M4 Dispatch, 30s timeout, no double assignment | Done; see load limits below |
| M5 SSE tracking with ETA | Done |
| M6 Signed payment webhook | Done |
| M7 AI support and delay reasons | Done |
| G1 Race tests | Done; two dispatch tests have failed when run beside the local Docker app, cause not confirmed |
| G2 Simulator | Done |
| Bonus: rate limiting | Done |
| Bonus: route batching, surge-aware assignment | Not built |

## AI usage log

| Tool | Used for |
|---|---|
| Claude Code (CLI) | Generated the code, tests, migrations and docs, one feature per prompt |
| Claude (chat) | Planned the steps, wrote the prompts, reviewed the code, corrected docs, guided deployment |
| Gemini API | Used inside the app for `/api/support/ask` |

My part: ran the prompts, set up Neon, Render and UptimeRobot, ran the live
tests and reported failures back.

Problems found through review and live testing, then fixed: pickup checked the
wrong state, rider capacity was never released, location API did not accept
`lat`/`lng`, scheduler timers ran in milliseconds instead of seconds, and the
AI tool always reported the rider offline.

## Known limits

- Load: 200 orders / 100 riders passed on local Docker. On the free live
  deployment only a 20 order / 20 rider run has completed, with about 44s average
  from order creation to delivery.
- Each location ping also reads Postgres once, to find orders to push to
  trackers.
- A picked-up order cannot be cancelled by anyone.
- ETA is straight-line distance at a fixed speed, not road routing.
- Runs as a single app instance.
- Without `LLM_API_KEY`, support answers come from a template.
