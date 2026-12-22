# CLAUDE.md — ride-app

This file is the single source of truth for how to work in this repository and
what the graders test (live deployment + 20-minute code walkthrough).
**You must be able to explain every line you change.** Write simple, readable
code. No clever abstractions. If you add a line, you own it.

There is no separate `BRIEF.md` file — the requirements below *are* the brief:
this CLAUDE.md plus `docs/DESIGN.md`.

---

## Stack (all verified compatible with Java 21)

| Layer | Choice | Version | Java 21 check |
|---|---|---|---|
| Language runtime | Java (Temurin) | 21 (`--release 21` compile, JRE 21 runtime) | native |
| Framework | Spring Boot | 3.5.16 | supports JDK 17, 21 and 24 |
| Build | Maven | 3.9.9 | runs on any JDK 11+ |
| Database (source of truth) | PostgreSQL | 15 (runtime/JDBC 42.7.15) | JDBC 42.7.x supports 21 |
| Cache / queue | Redis | 7 (GEO + Streams) | Lettuce (Boot managed) |
| Migrations | Flyway | Boot managed (11.x); PostgreSQL type via flyway-database-postgresql 11.7.2 runtime | runs on 21 |
| Security | Spring Security + JWT | jjwt 0.12.7 | Java 11+ |
| API docs | springdoc-openapi | 2.10.2 | Spring Boot 3.x; UI at `/docs` |
| Validation | spring-boot-starter-validation | Boot managed | Jakarta Bean Validation 3 |

Repository is a **one-deployable modular monolith, packages by feature**:
`com.rideapp.{common, auth, order, rider, dispatch, tracking, payment, support, eval}`.

---

## Invariants (non-negotiable, enforced in PostgreSQL — never in-memory locks)

1. **One order never has two riders.**
   `orders.rider_id` is a single nullable column. An offer/assignment is one
   conditional UPDATE:

   ```sql
   UPDATE orders SET status='OFFERED', rider_id=?, offered_at=now()
   WHERE id=? AND status='CREATED' AND rider_id IS NULL
   ```

   The DB row lock + `WHERE` clause serializes concurrent offers. No
   `synchronized`, no `ReentrantLock`, no `ConcurrentHashMap` in Java for this.

2. **A rider's reserved + active orders never exceed capacity.**

   ```sql
   UPDATE riders SET reserved_orders = reserved_orders + 1
   WHERE id=? AND reserved_orders + active_orders < capacity
   ```

   Backstopped by `CHECK (reserved_orders + active_orders <= capacity)` on
   `riders`.

3. Dispatch **never runs inside an HTTP request**. HTTP endpoints only record
   intent (create order, accept offer, update location). Dispatch runs in
   `DispatchScheduler` (`@Scheduled`, app JVM thread) and the Redis Streams
   consumer — both off the request threads.

---

## API contract (skeleton phase — feature stubs return 501 with the standard error envelope)

| Method | Path | Feature | Notes |
|---|---|---|---|
| POST | `/api/auth/register` | auth | skeleton stub |
| POST | `/api/auth/login` | auth | skeleton stub, issues JWT later |
| POST | `/api/orders` | order | skeleton stub |
| GET | `/api/orders/{id}` | order | skeleton stub |
| POST | `/api/orders/{id}/cancel` | order | skeleton stub |
| POST | `/api/riders` | rider | skeleton stub |
| POST | `/api/riders/{id}/location` | rider | writes to Redis GEO (not Postgres) |
| POST | `/api/dispatch/trigger` | dispatch | skeleton stub — triggers off-request dispatch |
| GET | `/api/tracking/orders/{id}` | tracking | skeleton stub |
| POST | `/api/payments/{orderId}` | payment | skeleton stub |
| POST | `/api/support/tickets` | support | skeleton stub |
| POST | `/api/eval/ratings` | eval | skeleton stub |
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
`TOKEN_INVALID`, `ORDER_ALREADY_ASSIGNED`, `RIDER_CAPACITY_EXCEEDED`,
`OFFER_EXPIRED`, `LATE_ACCEPT`, `NOT_IMPLEMENTED`, `INTERNAL_ERROR`.

All controllers throw `common.WebException(errorCode, message)`; the global
handler maps it to the envelope above. Trace id comes from header
`X-Trace-Id` (or is generated) and is echoed in response header `X-Trace-Id`.

---

## Test hooks (for the automated black-box tests; `test` profile only)

| Hook | Path | Behavior |
|---|---|---|
| Reset | `POST /api/test/reset` | `TRUNCATE app_users, riders, orders RESTART IDENTITY CASCADE` |
| Seed | `POST /api/test/seed` | inserts fixture riders (capacity 3) + `CREATED` orders |
| Test auth | `X-Test-User` / `X-Test-Roles` headers | `TestAuthFilter` builds an authentication from headers; JWT not required |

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
