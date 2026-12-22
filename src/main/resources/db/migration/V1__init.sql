-- Flyway migration V1: initial schema.
-- PostgreSQL is the source of truth. Redis (GEO + Streams) holds only caches
-- and the dispatch queue; nothing here depends on Redis being durable.

CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE app_users (
  id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  email      TEXT NOT NULL UNIQUE,
  role       TEXT NOT NULL CHECK (role IN ('CUSTOMER', 'RIDER')),
  password_hash TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE riders (
  id             UUID PRIMARY KEY REFERENCES app_users(id),
  capacity       INTEGER NOT NULL DEFAULT 3 CHECK (capacity > 0),
  active_orders  INTEGER NOT NULL DEFAULT 0 CHECK (active_orders >= 0),
  reserved_orders INTEGER NOT NULL DEFAULT 0 CHECK (reserved_orders >= 0),
  -- INVARIANT: reserved + active orders never exceed capacity (DB enforced).
  CONSTRAINT riders_capacity_not_exceeded
    CHECK (reserved_orders + active_orders <= capacity),
  status         TEXT NOT NULL DEFAULT 'OFFLINE' CHECK (status IN ('OFFLINE', 'ONLINE', 'BUSY')),
  version        BIGINT NOT NULL DEFAULT 0,
  updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE orders (
  id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  customer_id UUID NOT NULL REFERENCES app_users(id),
  rider_id    UUID REFERENCES app_users(id),   -- NULL while unassigned: one order, one rider
  status      TEXT NOT NULL
    CHECK (status IN ('CREATED', 'OFFERED', 'ACCEPTED', 'PICKED_UP', 'DROPPED', 'COMPLETED', 'CANCELLED')),
  offered_at  TIMESTAMPTZ,
  version     BIGINT NOT NULL DEFAULT 0,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Dispatcher scans: oldest unassigned orders first.
CREATE INDEX idx_orders_status_created ON orders (status, created_at);
-- Lookup: orders currently handled by a rider.
CREATE INDEX idx_orders_rider ON orders (rider_id) WHERE rider_id IS NOT NULL;
-- INVARIANT: a rider never has two orders in transport at the same time.
CREATE UNIQUE INDEX idx_one_active_order_per_rider ON orders (rider_id)
  WHERE status IN ('ACCEPTED', 'PICKED_UP', 'DROPPED');
