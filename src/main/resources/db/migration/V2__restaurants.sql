-- Flyway migration V2: restaurants with location.
-- Dispatch needs each restaurant's pickup location (from /api/eval/actors
-- "near") so the nearest restaurant can be found for an order.
CREATE TABLE restaurants (
  id          UUID PRIMARY KEY REFERENCES app_users(id),
  name        TEXT,
  latitude    DOUBLE PRECISION NOT NULL,
  longitude   DOUBLE PRECISION NOT NULL,
  updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Radius / nearest-restaurant queries filter by location.
CREATE INDEX idx_restaurants_location ON restaurants (latitude, longitude);
