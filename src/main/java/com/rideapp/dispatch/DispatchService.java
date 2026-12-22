package com.rideapp.dispatch;

import org.springframework.stereotype.Service;

/**
 * Skeleton dispatch service. Intended implementation (not yet):
 *
 * offerNextOrders:
 *   SELECT id FROM orders WHERE status='CREATED' ORDER BY created_at FOR UPDATE SKIP LOCKED
 *   for each order, for each eligible ONLINE rider:
 *     UPDATE riders SET reserved_orders = reserved_orders + 1
 *       WHERE id=? AND reserved_orders + active_orders < capacity   -- capacity guard
 *     UPDATE orders SET status='OFFERED', rider_id=?, offered_at=now()
 *       WHERE id=? AND status='CREATED' AND rider_id IS NULL        -- one rider per order
 *     XADD dispatch:offers * orderId riderId offeredAt ttl
 *
 * acceptOffer:
 *   UPDATE orders SET status='ACCEPTED', updated_at=now()
 *     WHERE id=? AND status='OFFERED' AND rider_id=? AND offered_at + :ttl > now()  -- late-accept guard
 *   UPDATE riders SET active_orders = active_orders + 1, reserved_orders = reserved_orders - 1 WHERE id=?
 *   XACK dispatch:offers dispatchers <messageId>
 *
 * Every write above is a conditional UPDATE — PostgreSQL enforces the
 * invariants; no synchronized blocks anywhere in this package.
 */
@Service
public class DispatchService {
}
