# CLAUDE.md — ride-app (Tomato Live)

This file is the single source of truth for how to work in this repository and
what the graders test (live deployment + 20-minute code walkthrough).
**You must be able to explain every line you change.** Write simple, readable
code. No clever abstractions. If you add a line, you own it.

The authoritative requirements live in `docs/BRIEF.md` (the brief). This file
plus `docs/DESIGN.md` are derived from it. Where the brief is silent, the
assumption is listed explicitly in DESIGN.md §6.

---

## Submission rules (live deployment + repo)

- The public GitHub repo must contain **README.md** and **ARCHITECTURE.md**.
- The deployed live link must **work without me** and stay up until **31 Jan 2027**.
- Keep these rules visible in both `CLAUDE.md` and `docs/DESIGN.md`.

---

## Stack (all verified compatible with Java 21)

| Layer | Choice | Version | Java 21 check |
|---|---|---|---|
| Language runtime | Java (Temurin) | 21 (`--release 21` compile, JRE 21 runtime) | native |
| Framework | Spring Boot | 3.5.16 | supports JDK 17, 21 and 24 |
| Build | Maven | 3.9.9 | runs on any JDK 11+ |
| Database (source of truth) | PostgreSQL | 15 (runtime/JDBC 42.7.15) | JDBC 42.7.x supports 21 |
| Cache / queue | Redis | 7 (GEO + Streams) | Lettuce (Boot managed) |
| Migrations | Flyway | Boot managed (11.x); flyway-database-postgresql 11.7.2 runtime | runs on 21 |
| Security | Spring Security + JWT | jjwt 0.12.7 | Java 11+ |
| API docs | springdoc-openapi | 2.10.2 | Spring Boot 3.x; UI at `/docs` |
| Validation | spring-boot-starter-validation | Boot managed | Jakarta Bean Validation 3 |

Repository is a **one-deployable modular monolith, packages by feature**:
`com.rideapp.{common, auth, order, rider, dispatch, tracking, payment, support, eval}`.

> **Phase note:** M1 auth (JWT) and the eval hook are implemented in this
> commit. Remaining brief features (order lifecycle, dispatch, tracking,
> payment webhook, AI support) are deliberately not implemented yet; their
> endpoints exist as 501 NOT_IMPLEMENTED skeletons so `/docs` stays truthful.
> Only `/health`, `/docs`, auth, and eval are fully implemented.

---

## Roles

Four brief roles (JWT auth, M1): **customer, restaurant, rider, admin**.

`app_users.role` is CHECK-constrained to `('CUSTOMER','RESTAURANT','RIDER','ADMIN')`.

---

## Order state machine (exactly as in the brief)

`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, plus terminal `CANCELLED`.

| From | To | Trigger / guard | Who |
|---|---|---|---|
| PLACED | ACCEPTED | restaurant accepts, only after payment succeeds (M6) | restaurant |
| ACCEPTED | READY | food ready | restaurant |
| READY | ACCEPTED | dispatcher offers → rider accepts within 30s | dispatcher / rider |
| ACCEPTED | PICKED_UP | rider marks pickup | rider |
| PICKED_UP | DELIVERED | rider marks drop-off | rider |
| PLACED / ACCEPTED / READY | CANCELLED | customer cancels (cancellation rules) | customer |

`CANCELLED` and `DELIVERED` are terminal.

Cancellation rules: a customer may cancel while the order is not yet picked up;
once `PICKED_UP`/terminal, cancellation goes through support.

---

## Invariants (non-negotiable, enforced in PostgreSQL — never in-memory locks)

1. **One order never has two riders.**
   `orders.rider_id` is a single nullable column. Assignment is one conditional
   UPDATE:

   ```sql
   UPDATE orders SET rider_id=?, status='ACCEPTED'
   WHERE id=? AND status='READY' AND rider_id IS NULL
   ```

   The DB row lock + `WHERE` clause serializes concurrent accepts. No
   `synchronized`, no `ReentrantLock`, no `ConcurrentHashMap` in Java for this.

2. **A rider's reserved + active orders never exceed capacity.**

   ```sql
   UPDATE riders SET reserved_orders = reserved_orders + 1
   WHERE id=? AND reserved_orders + active_orders < capacity
   ```

   Backstopped by `CHECK (reserved_orders + active_orders <= capacity)` on
   `riders`. Several active orders per rider are allowed — there is NO
   one-active-order unique index (deliberate, per the brief).

3. **Dispatch never runs inside an HTTP request.** HTTP endpoints only record
   intent (create order, accept offer, update location). Dispatch runs in
   `DispatchScheduler` (`@Scheduled`, app JVM thread) and the Redis Streams
   consumer — both off the request threads.

   **Idle app must not query Postgres.** Schedulers must not poll Postgres when
   there is no work (offers sweep, re-dispatch, location sweeper). They only
   act when Redis/or the DB signals pending work. Render/Neon computes are
   billed by active time; an idle app holding a connection burns free compute
   hours. Hikari `minimum-idle=0` and `/health` never touches Postgres.

---

## Design requirements (covered in docs/DESIGN.md)

- 4 roles and who can do each order-state transition (§order states above)
- An **offers** table with `offer_id` and `expiry` (`expires_at`)
- Rider capacity from the eval hook (`POST /api/eval/actors rider_capacity`);
  several active orders per rider allowed (no one-active-order unique index)
- **Redis Streams** dispatch queue, fed only **after the DB commit**, with
  recovery (XAUTOCLAIM of unacked entries + sweeper)
- **30s offer timeout**, late accept rejected, **60s rider offline** (silent
  pings), **radius search** for nearest rider
- **SSE tracking** with rider location, status, and **ETA** that updates
- **Payment webhook** signature verification + replay protection
- **Idempotency-Key** on order creation
- **AI support** (`POST /api/support/ask`) via tool calls, grounded in real
  order data, never inventing a status

---

## API contract (skeleton phase — feature stubs return 501 with the standard error envelope)

| Method | Path | Feature | Notes |
|---|---|---|---|
| POST | `/api/auth/register` | auth | public; role ∈ {customer, restaurant, rider}, never admin; issues JWT |
| POST | `/api/auth/login` | auth | validates credentials; issues JWT |
| GET | `/api/auth/me` | auth | authenticated any role; returns caller profile |
| GET | `/api/auth/admin/me` | auth | ADMIN only; demonstrates role checks (403 for non-admin) |
| POST | `/api/orders` | order | **Idempotency-Key** header; skeleton stub |
| POST | `/api/orders/{id}/status` | order | skeleton stub |
| POST | `/api/riders/{id}/location` | rider | writes to Redis GEO (not Postgres) |
| POST | `/api/riders/{id}/offers/{offerId}/accept` | dispatch | skeleton stub |
| GET | `/api/orders/{id}` | order | skeleton stub |
| GET | `/api/orders/{id}/track` | tracking | SSE channel (or WebSocket documented in README) |
| POST | `/api/payments/webhook` | payment | signed webhook; secret `whsec_aiopen_r2_test` |
| POST | `/api/eval/actors` | eval | test hook; env-flagged on deployment |
| GET | `/api/riders/{id}/offers` | dispatch | test hook |
| GET | `/health` | — | always implemented |
| GET | `/docs` | — | springdoc UI |
| GET | `/v3/api-docs` | — | OpenAPI JSON |

### Consistent JSON error format (global exception handler)

```json
{
  "timestamp": "2026-12-22T10:15:30Z",
  "status": 400,
  "error": {
    "code": "VALIDATION_FAILED",
    "message": "pickup location is required",
    "traceId": "a1b2c3d4-e5f6-7890-abcd-ef1234567890"
  }
}
```

`error.code` values (enum `common.ErrorCode`): `VALIDATION_FAILED`,
`MISSING_PARAMETER`, `RESOURCE_NOT_FOUND`, `INVALID_CREDENTIALS`,
`TOKEN_INVALID`, `FORBIDDEN`, `ORDER_ALREADY_ASSIGNED`, `RIDER_CAPACITY_EXCEEDED`,
`OFFER_EXPIRED`, `LATE_ACCEPT`, `NOT_IMPLEMENTED`, `INTERNAL_ERROR`.

All controllers throw `common.WebException(errorCode, message)`; the global
handler maps it to the envelope above. Trace id comes from header
`X-Trace-Id` (or is generated) and is echoed in response header `X-Trace-Id`.

---

## Test hooks (for the automated black-box tests; per brief)

| Hook | Path | Behavior |
|---|---|---|
| Eval actors | `POST /api/eval/actors` | `{"riders":n,"restaurants":n,"customers":n,"near":{"lat","lng"},"rider_capacity":2}` → riders/restaurants/customers with id+token; enable via env flag on deployment |
| Rider offers | `GET /api/riders/{id}/offers` | `{"offers":[{"offer_id","order_id"}]}` |
| Payment webhook | `POST /api/payments/webhook` | body `{"id","type":"payment.succeeded","data":{"order_id","amount"}}`, header `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret,"<t>.<raw body>")>`; secret `whsec_aiopen_r2_test` |

>The `POST /api/test/reset` and `POST /api/test/seed` hooks plus `TestAuthFilter`
>were removed in this phase (they belong to the old skeleton). They are not part
>of the brief and are deferred along with feature implementation.

---

Run locally:
```
mvn -q verify                                    # build + unit tests
docker compose up -d --build                     # postgres + redis + app
curl -i http://localhost:8080/health             # must be 200
curl -i http://localhost:8080/docs               # springdoc UI must load
```

Coding rules: Java 21 language level; records for DTOs; `NamedParameterJdbcTemplate`
(plain JDBC, no JPA); controllers return the standard error envelope via
`common.WebException`; SLF4J logging; every new public method needs a one-line
comment explaining *why* it exists.
