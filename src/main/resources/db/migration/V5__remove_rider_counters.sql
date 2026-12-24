-- Flyway migration V5: drop the rider capacity counter columns.
--
-- The reserved_orders / active_orders counters were never released on
-- DELIVERED or CANCELLED, so they drifted from reality and could not enforce
-- capacity. Capacity is now computed on demand, under the rider row lock
-- (SELECT ... FOR UPDATE), as:
--   pending unexpired offers for this rider
-- + orders with this rider_id in READY or PICKED_UP
-- compared against capacity. No more counters to leak.
--
-- The old CHECK constraint (riders_capacity_not_exceeded) referenced the
-- dropped columns, so it is dropped first.

ALTER TABLE riders DROP CONSTRAINT IF EXISTS riders_capacity_not_exceeded;
ALTER TABLE riders DROP COLUMN IF EXISTS reserved_orders;
ALTER TABLE riders DROP COLUMN IF EXISTS active_orders;
