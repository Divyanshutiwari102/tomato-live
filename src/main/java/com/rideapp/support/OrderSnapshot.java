package com.rideapp.support;

import java.util.Map;

/**
 * One real snapshot of an order: status, rider_assigned, rider_online,
 * position, eta_seconds and delay_reason — all computed from live DB/Redis
 * data by SupportService. It is the single source of truth fed to the LLM
 * prompt, the LLM's tools (get_order / get_rider_position) and the template,
 * so the model is never handed a stale hardcoded "rider is offline" snapshot.
 */
public record OrderSnapshot(
    String order_id,
    String status,
    String rider_assigned,   // null when the order has no rider assigned yet
    boolean rider_online,    // true only when the assigned rider pinged recently
    Map<String, Object> position, // {"lat":..,"lng":..} or null
    Double eta_seconds,      // null when no meaningful ETA exists (e.g. cancelled)
    String delay_reason      // null when real data shows no clear delay
) {}
