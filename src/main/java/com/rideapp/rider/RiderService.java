package com.rideapp.rider;

import org.springframework.stereotype.Service;

/**
 * Skeleton rider service. Intended implementation (not yet):
 *
 * setLocation:  GEOADD rider:locations <lon> <lat> <id>          -- O(log N)
 *               XADD rider:locations:<id> MAXLEN ~1000 ...       -- O(1)
 * reserve:      UPDATE riders SET reserved_orders = reserved_orders + 1
 *               WHERE id=? AND reserved_orders + active_orders < capacity
 * release:      UPDATE riders SET active_orders = active_orders + 1,
 *                                  reserved_orders = reserved_orders - 1
 *               WHERE id = ?
 *
 * reserve/release are conditional UPDATEs: PostgreSQL row lock + WHERE clause,
 * never an in-memory lock (CLAUDE.md invariant 2).
 */
@Service
public class RiderService {
}
