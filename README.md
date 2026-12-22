# ride-app — Tomato Live (order dispatch + live tracking backend)

One-deployable Spring Boot monolith (Java 21) that dispatches food-delivery
orders to the nearest free rider and streams live tracking with ETA.

## Requirements

- Java 21 (Temurin)
- Maven 3.9.9
- Docker + Docker Compose (Postgres 15, Redis 7)

## Stack

| Layer | Choice |
|---|---|
| Runtime | Java 21 |
| Framework | Spring Boot 3.5.16 |
| DB | PostgreSQL 15 (Flyway migrations) |
| Cache / queue | Redis 7 (GEO + Streams) |
| Security | Spring Security + JWT (M1 deferred) |
| Docs | springdoc-openapi at `/docs` |
| Build | Maven |

## Run locally

```
mvn -q verify
docker compose up -d --build
curl -i http://localhost:8080/health      # 200
curl -i http://localhost:8080/docs         # springdoc UI
```

## API contract (skeleton phase)

Endpoints named in the brief exist as `501 NOT_IMPLEMENTED` skeletons so
`/docs` stays truthful; features are implemented in the next phase.

| Method | Path | Feature |
|---|---|---|
| POST | `/api/orders` | order (Idempotency-Key header) |
| POST | `/api/orders/{id}/status` | order |
| POST | `/api/riders/{id}/location` | rider (Redis GEO) |
| POST | `/api/riders/{id}/offers/{offerId}/accept` | dispatch |
| GET | `/api/orders/{id}` | order |
| GET | `/api/orders/{id}/track` | tracking (SSE) |
| POST | `/api/payments/webhook` | payment (signed webhook) |
| POST | `/api/eval/actors` | eval test hook (env-flagged) |
| GET | `/api/riders/{id}/offers` | dispatch test hook |
| GET | `/health` | health |
| GET | `/docs` | OpenAPI UI |

Error envelope: `{"timestamp","status":{"code","message","traceId"}}` + `X-Trace-Id`.

## Submission rules

- Public repo contains `README.md` and `ARCHITECTURE.md`.
- Live link works without the author and stays up until **31 Jan 2027**.

## Next

Implement the brief features: JWT auth (4 roles), the order state machine,
Redis GEO / dispatch with offers + 30s TTL, SSE tracking with ETA, signed
payment webhook with replay protection, and AI-supported `/api/support/ask`.
