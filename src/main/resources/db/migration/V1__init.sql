-- Flyway migration V1: initial schema.
-- PostgreSQL is the source of truth. Redis (GEO + Streams) holds only caches
-- and the dispatch queue; nothing here depends on Redis being durable.
-- Schema reflects the Tomato Live brief (order dispatch + live tracking).

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- Four brief roles: customer, restaurant, rider, admin.
CREATE TABLE app_users (
  id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  email        TEXT NOT NULL UNIQUE,
  role         TEXT NOT NULL
    CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
  password_hash TEXT NOT NULL,
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Riders can carry several active orders (capacity governs concurrency; there
-- is NO one-active-order unique index per the brief). Capacity default mirrors
-- the eval hook (POST /api/eval/actors rider_capacity: 2).
-- INVARIANT: reserved_orders + active_orders <= capacity (DB enforced).
CREATE TABLE riders (
  id             UUID PRIMARY KEY REFERENCES app_users(id),
  capacity       INTEGER NOT NULL DEFAULT 2 CHECK (capacity > 0),
  active_orders  INTEGER NOT NULL DEFAULT 0 CHECK (active_orders >= 0),
  reserved_orders INTEGER NOT NULL DEFAULT 0 CHECK (reserved_orders >= 0),
  CONSTRAINT riders_capacity_not_exceeded
    CHECK (reserved_orders + active_orders <= capacity),
  status         TEXT NOT NULL DEFAULT 'OFFLINE'
    CHECK (status IN ('OFFLINE', 'ONLINE', 'BUSY')),
  last_seen_at   TIMESTAMPTZ,
  version        BIGINT NOT NULL DEFAULT 0,
  updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Order lifecycle exactly as in the brief:
-- PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED, plus terminal CANCELLED.
-- total is stored in cents. idempotency_key makes order creation idempotent
-- (Idempotency-Key header on POST /api/orders).
-- rider_id is a single nullable column: one order is never assigned to two
-- riders (the accepting conditional UPDATE guards this).
CREATE TABLE orders (
  id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  customer_id    UUID NOT NULL REFERENCES app_users(id),
  restaurant_id  UUID REFERENCES app_users(id),
  rider_id       UUID REFERENCES app_users(id),
  status         TEXT NOT NULL
    CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
  total          INTEGER NOT NULL DEFAULT 0,
  idempotency_key TEXT UNIQUE,
  version        BIGINT NOT NULL DEFAULT 0,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Dispatcher scans oldest ready, unassigned orders first (FIFO).
CREATE INDEX idx_orders_ready_unassigned ON orders (created_at)
  WHERE status = 'READY' AND rider_id IS NULL;
-- Lookup: orders currently handled by a rider.
CREATE INDEX idx_orders_rider ON orders (rider_id) WHERE rider_id IS NOT NULL;

-- Offers: one offer links a READY order to a rider with an expiry (offer_id +
-- expiry per the brief). One pending offer per order so an order is never
-- offered to two riders; offer TTL default 30s, late accept rejected.
CREATE TABLE offers (
  offer_id    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  order_id    UUID NOT NULL REFERENCES orders(id),
  rider_id    UUID NOT NULL REFERENCES app_users(id),
  offered_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at  TIMESTAMPTZ NOT NULL,
  status      TEXT NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'DECLINED'))
);

-- One pending offer per order so an order is never offered to two riders.
CREATE UNIQUE INDEX idx_one_pending_offer_per_order ON offers (order_id)
  WHERE status = 'PENDING';

-- Rider location write history (Redis GEO is the live store; this is only a
-- crash-recovery snapshot, written lazily off-request).
CREATE TABLE IF NOT EXISTS riders_last_location (
  rider_id UUID PRIMARY KEY REFERENCES app_users(id),
  longitude DOUBLE PRECISION NOT NULL,
  latitude  DOUBLE PRECISION NOT NULL,
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
