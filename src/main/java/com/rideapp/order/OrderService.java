package com.rideapp.order;

import org.springframework.stereotype.Service;

/**
 * Skeleton order service. Intended implementation (not yet):
 *
 * create:   INSERT INTO orders (customer_id, status) VALUES (?, 'CREATED')
 *           RETURNING id, status, rider_id
 * cancel:   UPDATE orders SET status='CANCELLED', updated_at=now()
 *           WHERE id=? AND customer_id=? AND status IN ('CREATED','OFFERED')
 *
 * Neither the create nor the cancel path assigns a rider or checks capacity —
 * that is dispatch's job and it never runs inside these HTTP handlers
 * (DESIGN §3, invariant 4 in CLAUDE.md).
 */
@Service
public class OrderService {
}
