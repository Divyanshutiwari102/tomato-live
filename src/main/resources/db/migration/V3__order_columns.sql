-- Flyway migration V3: order lifecycle columns (M2) and payment events (M6).
-- Idempotency keys are scoped per customer, so the global unique on
-- idempotency_key is replaced by a (customer_id, idempotency_key) index.

ALTER TABLE orders ADD COLUMN paid BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE orders ADD COLUMN items TEXT;
ALTER TABLE orders ADD COLUMN drop_lat DOUBLE PRECISION;
ALTER TABLE orders ADD COLUMN drop_lng DOUBLE PRECISION;
ALTER TABLE orders ADD COLUMN idempotency_body_hash TEXT;

-- The brief: idempotency keys are scoped per customer.
ALTER TABLE orders DROP CONSTRAINT orders_idempotency_key_key;
CREATE UNIQUE INDEX idx_one_order_per_customer_key
  ON orders (customer_id, idempotency_key) WHERE idempotency_key IS NOT NULL;

-- Recorded webhook events for replay protection (M6).
CREATE TABLE payment_events (
  event_id    TEXT PRIMARY KEY,
  order_id    UUID NOT NULL REFERENCES orders(id),
  type        TEXT NOT NULL,
  amount      INTEGER NOT NULL,
  received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  processed   BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE INDEX idx_payment_events_order ON payment_events(order_id);

-- Orders a customer can cancel are PLACED/ACCEPTED/READY and not yet assigned.
CREATE INDEX idx_orders_customer_status ON orders (customer_id, status);
