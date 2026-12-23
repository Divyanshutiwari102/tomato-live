-- Flyway migration V4: decimal amounts (M2/M6).
-- Order totals and webhook amounts can be decimal; compare with BigDecimal.compareTo.
ALTER TABLE orders ALTER COLUMN total TYPE NUMERIC;
ALTER TABLE payment_events ALTER COLUMN amount TYPE NUMERIC;
