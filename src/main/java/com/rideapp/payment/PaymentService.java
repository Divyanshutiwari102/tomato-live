package com.rideapp.payment;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * M6: processes a payment webhook exactly once. The event id is deduplicated at
 * the database level (replays change nothing); on payment.succeeded the amount
 * must equal the order total and the order is marked paid in the same
 * transaction that records the event.
 */
@Service
public class PaymentService {

  private final NamedParameterJdbcTemplate jdbc;

  public PaymentService(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /** Why: handle one webhook event idempotently — replays return without side effects. */
  @Transactional
  public Outcome handle(String eventId, long receivedAt, String type, String orderId,
                        Integer amount) {
    // Reject webhooks for orders that do not exist.
    Integer orderTotal = jdbc.queryForObject(
        "SELECT total FROM orders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), Integer.class);
    if (orderTotal == null) {
      throw new WebException(ErrorCode.RESOURCE_NOT_FOUND, "unknown order_id in webhook");
    }
    if ("payment.succeeded".equals(type) && !amount.equals(orderTotal)) {
      throw new WebException(ErrorCode.VALIDATION_FAILED,
          "webhook amount " + amount + " does not match order total " + orderTotal);
    }
    // Record the event id; if it is already present this is a replay — ignore.
    Integer inserted = jdbc.update(
        "INSERT INTO payment_events (event_id, order_id, type, amount, received_at, processed) " +
        "VALUES (:eventId, CAST(:orderId AS uuid), :type, :amount, to_timestamp(:receivedAt), FALSE) " +
        "ON CONFLICT (event_id) DO NOTHING",
        new MapSqlParameterSource()
            .addValue("eventId", eventId)
            .addValue("orderId", orderId)
            .addValue("type", type)
            .addValue("amount", amount)
            .addValue("receivedAt", receivedAt));
    if (inserted == null || inserted == 0) {
      return Outcome.REPLAYED;
    }
    if ("payment.succeeded".equals(type)) {
      jdbc.update("UPDATE orders SET paid = TRUE, updated_at = now() WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", orderId));
      return Outcome.PROCESSED;
    }
    return Outcome.PROCESSED;
  }

  public enum Outcome {
    PROCESSED, REPLAYED
  }
}
