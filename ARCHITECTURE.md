# Architecture — ride-app (Tomato Live)

## Overview

One-deployable modular monolith (Java 21, Spring Boot 3.5.16) for order
dispatch and live tracking. Packages by feature under `com.rideapp`:
`common`, `auth`, `order`, `rider`, `dispatch`, `tracking`, `payment`,
`support`, `eval`. PostgreSQL is the source of truth; Redis (GEO + Streams)
holds rider locations and the dispatch queue only.

> This phase deliberately does not implement features ("do not implement
> features"). Endpoints named in the brief are `501 NOT_IMPLEMENTED` skeletons.
> Only `/health` and `/docs` are implemented. Feature implementation is the
> next phase.

## Roles

Four JWT roles (M1, deferred): customer, restaurant, rider, admin.

## Order state machine (exactly as in the brief)

`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, plus terminal `CANCELLED`.
Cancellation allowed before pickup; after pickup, via support.

## Invariants (enforced in PostgreSQL, never in-memory locks)

1. One order, one rider — `orders.rider_id` single nullable column; assignment
   is a conditional UPDATE guarded by `status='READY' AND rider_id IS NULL`.
2. Rider reserved + active orders never exceed capacity — `CHECK` constraint +
   conditional reserve UPDATE. Several active orders per rider allowed (no
   one-active-order unique index, per brief).
3. Dispatch never runs inside an HTTP request.

## Dispatch

Redis-fed off-request: scheduler picks READY orders, radius-searches nearest
ONLINE rider via Redis GEO, checks capacity, inserts an `offers` row (`offer_id`
+ `expires_at`, TTL default 30s) and appends to Redis Stream `dispatch:offers`
**after the DB commit**. Rider accept flips `READY→ACCEPTED` conditionally.
Offer timeout sweeps expired offers back to READY; late accept → 409.
Crash recovery via `XAUTOCLAIM` of unacked stream entries + idempotent sweeper.

## Tracking

SSE `GET /api/orders/{id}/track`: rider position from Redis GEO, order status,
ETA updated as the rider moves. Rider pings every 5s to Redis GEO; silent 60s
→ offline.

## Payments

Signed webhook `POST /api/payments/webhook`, HMAC-SHA256 with secret
`whsec_aiopen_r2_test`, replay protection via webhook id, idempotent
processing. Order creation idempotent via `Idempotency-Key`.

## AI support

`POST /api/support/ask` answers "where is my order?" / "why is it late?" from
real order data via tool calls, never inventing a status.

## Deployment

`docker compose` (Postgres 15, Redis 7, app). Live link must work without the
author and stay up until 31 Jan 2027.

## Submission rules

Public repo contains this `ARCHITECTURE.md` and `README.md`.
