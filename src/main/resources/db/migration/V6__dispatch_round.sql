-- Flyway migration V6: dispatch offering rounds.
--
-- Once every online nearby rider has been offered an order in the current
-- round and none could take it (capacity offline), the order gets stuck:
-- offeredRidersForOrder covers every rider so no new offer can ever be made.
-- A dispatch round lets us start over: the order's dispatch_round is bumped
-- and the next sweep re-offers from a clean offered set.
--
-- offers.round records which round each offer belongs to so
-- offeredRidersForOrder only considers the current round. orders.dispatch_round
-- is the current round for an order and is bumped under the order row lock.

ALTER TABLE offers ADD COLUMN IF NOT EXISTS round INTEGER NOT NULL DEFAULT 1;
ALTER TABLE orders ADD COLUMN IF NOT EXISTS dispatch_round INTEGER NOT NULL DEFAULT 1;
