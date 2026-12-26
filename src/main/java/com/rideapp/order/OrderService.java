package com.rideapp.order;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Order lifecycle (M2): create orders in PLACED state, idempotently per
 * (customer, idempotency key); role- and owner-gated status transitions done
 * with single conditional UPDATEs (PostgreSQL row lock serialization, never
 * Java locks). A valid transition attempted by the wrong role or non-owner
 * returns 403; an illegal state change returns 409. When an order becomes
 * READY it is published to the Redis dispatch stream only after the DB commit;
 * the dispatch worker itself is not built yet (M4).
 */
@Service
public class OrderService {

  private static final Logger log = LoggerFactory.getLogger(OrderService.class);

  // Forward, legal transitions exactly as in the brief.
  private static final Map<String, String> NEXT = Map.of(
      "PLACED", "ACCEPTED,CANCELLED",
      "ACCEPTED", "READY,CANCELLED",
      "READY", "PICKED_UP,CANCELLED",
      "PICKED_UP", "DELIVERED");

  private final NamedParameterJdbcTemplate jdbc;
  private final StringRedisTemplate redis;
  private final ApplicationEventPublisher events;

  public OrderService(NamedParameterJdbcTemplate jdbc, StringRedisTemplate redis,
                      ApplicationEventPublisher events) {
    this.jdbc = jdbc;
    this.redis = redis;
    this.events = events;
  }

  public record OrderRow(String id, String customerId, String restaurantId, String riderId,
                         String status, BigDecimal total, Boolean paid,
                         String idempotencyBodyHash, Double dropLat, Double dropLng,
                         java.time.Instant createdAt, java.time.Instant updatedAt) {}

  private static final org.springframework.jdbc.core.RowMapper<OrderRow> MAPPER =
      (rs, rowNum) -> new OrderRow(
          rs.getString("id"), rs.getString("customer_id"), rs.getString("restaurant_id"),
          rs.getString("rider_id"), rs.getString("status"), rs.getBigDecimal("total"),
          rs.getBoolean("paid"), rs.getString("idempotency_body_hash"),
          rs.getObject("drop_lat", Double.class), rs.getObject("drop_lng", Double.class),
          toInstant(rs, "created_at"), toInstant(rs, "updated_at"));

  /** Why: create a PLACED order; same key + same body returns the same order, same key + different body returns 409. */
  @Transactional
  public OrderRow create(String customerId, String restaurantId, String items, BigDecimal total,
                         Double dropLat, Double dropLng, String idempotencyKey, String bodyHash) {
    requireUuid(customerId, "customer_id");
    requireUuid(restaurantId, "restaurant_id");
    if (idempotencyKey == null || idempotencyKey.isBlank()) {
      throw new WebException(ErrorCode.MISSING_PARAMETER, "idempotency key required");
    }
    if (total == null) {
      total = BigDecimal.ZERO;
    }
    String id = UUID.randomUUID().toString();
    Integer rows = jdbc.update(
        "INSERT INTO orders (id, customer_id, restaurant_id, items, total, drop_lat, drop_lng, " +
        "status, idempotency_key, idempotency_body_hash, paid, version, created_at, updated_at) " +
        "VALUES (CAST(:id AS uuid), CAST(:customerId AS uuid), CAST(:restaurantId AS uuid), :items, :total, " +
        ":dropLat, :dropLng, 'PLACED', :key, :bodyHash, FALSE, 0, now(), now()) " +
        "ON CONFLICT (customer_id, idempotency_key) DO NOTHING",
        new MapSqlParameterSource()
            .addValue("id", id)
            .addValue("customerId", customerId)
            .addValue("restaurantId", restaurantId)
            .addValue("items", items)
            .addValue("total", total)
            .addValue("dropLat", dropLat)
            .addValue("dropLng", dropLng)
            .addValue("key", idempotencyKey)
            .addValue("bodyHash", bodyHash));
    if (rows == null || rows == 0) {
      // The unique constraint on (customer_id, idempotency_key) serializes concurrent
      // inserts; the loser lands here and reads the winner's row.
      OrderRow existing = findByCustomerKey(customerId, idempotencyKey);
      if (!bodyHash.equals(existing.idempotencyBodyHash())) {
        throw new WebException(ErrorCode.IDEMPOTENCY_CONFLICT,
            "idempotency key already used with a different request body");
      }
      return existing;
    }
    return findById(id);
  }

  /** Why: return an order for lookup, after the caller's access right was checked. */
  public OrderRow findById(String id) {
    requireUuid(id, "order_id");
    try {
      return jdbc.queryForObject(
          "SELECT id, customer_id, restaurant_id, rider_id, status, total, paid, " +
          "idempotency_body_hash, drop_lat, drop_lng, created_at, updated_at FROM orders WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", id), MAPPER);
    } catch (EmptyResultDataAccessException e) {
      throw new WebException(ErrorCode.RESOURCE_NOT_FOUND, "order not found");
    }
  }

  /** Why: the customer's latest non-terminal order; used when support/ask omits the order id. */
  public OrderRow findLatestActiveOrder(String customerId) {
    requireUuid(customerId, "customer_id");
    try {
      return jdbc.queryForObject(
          "SELECT id, customer_id, restaurant_id, rider_id, status, total, paid, " +
          "idempotency_body_hash, drop_lat, drop_lng, created_at, updated_at " +
          "FROM orders WHERE customer_id = CAST(:id AS uuid) AND status NOT IN ('DELIVERED', 'CANCELLED') " +
          "ORDER BY updated_at DESC, created_at DESC LIMIT 1",
          new MapSqlParameterSource().addValue("id", customerId), MAPPER);
    } catch (EmptyResultDataAccessException e) {
      throw new WebException(ErrorCode.RESOURCE_NOT_FOUND, "no active order for this customer");
    }
  }

  /** Why: every non-terminal order, latest first; used by the admin delays view. */
  public List<OrderRow> activeOrders() {
    return jdbc.query(
        "SELECT id, customer_id, restaurant_id, rider_id, status, total, paid, " +
        "idempotency_body_hash, drop_lat, drop_lng, created_at, updated_at " +
        "FROM orders WHERE status NOT IN ('DELIVERED', 'CANCELLED') " +
        "ORDER BY updated_at DESC, created_at DESC",
        new MapSqlParameterSource(), MAPPER);
  }

  private OrderRow findByCustomerKey(String customerId, String idempotencyKey) {
    return jdbc.queryForObject(
        "SELECT id, customer_id, restaurant_id, rider_id, status, total, paid, " +
        "idempotency_body_hash, drop_lat, drop_lng, created_at, updated_at FROM orders " +
        "WHERE customer_id = CAST(:customerId AS uuid) AND idempotency_key = :key",
        new MapSqlParameterSource()
            .addValue("customerId", customerId).addValue("key", idempotencyKey), MAPPER);
  }

  /** Why: advance an order one step through its state machine, guarded by role, owner and current status. */
  @Transactional
  public OrderRow transition(String orderId, String userId, String role, String toStatus) {
    requireUuid(orderId, "order_id");
    OrderRow order = findById(orderId);
    String from = order.status();
    String allowed = NEXT.get(from);
    if (allowed == null || !List.of(allowed.split(",")).contains(toStatus)) {
      throw new WebException(ErrorCode.INVALID_TRANSITION,
          "order " + orderId + " cannot move from " + from + " to " + toStatus);
    }

    // A valid transition attempted by the wrong role or non-owner is 403.
    switch (toStatus) {
      case "ACCEPTED":
        if (!"RESTAURANT".equals(role) || !order.restaurantId().equals(userId)) {
          throw new WebException(ErrorCode.FORBIDDEN,
              "only the restaurant that owns the order can accept it");
        }
        if (!Boolean.TRUE.equals(order.paid())) {
          throw new WebException(ErrorCode.INVALID_TRANSITION,
              "order can be accepted only after payment has succeeded");
        }
        break;
      case "READY":
        if (!"RESTAURANT".equals(role) || !order.restaurantId().equals(userId)) {
          throw new WebException(ErrorCode.FORBIDDEN,
              "only the restaurant that owns the order can mark it ready");
        }
        break;
      case "PICKED_UP":
        // riderId may be null; userId.equals(null) is false, so no NPE here.
        if (!"RIDER".equals(role) || !userId.equals(order.riderId())) {
          throw new WebException(ErrorCode.FORBIDDEN,
              "only the assigned rider can mark the order picked up");
        }
        break;
      case "DELIVERED":
        if (!"RIDER".equals(role) || !userId.equals(order.riderId())) {
          throw new WebException(ErrorCode.FORBIDDEN,
              "only the assigned rider can mark the order delivered");
        }
        break;
      case "CANCELLED":
        if (!"CUSTOMER".equals(role) || !order.customerId().equals(userId)) {
          throw new WebException(ErrorCode.FORBIDDEN,
              "only the customer who owns the order can cancel it");
        }
        break;
      default:
        throw new WebException(ErrorCode.INVALID_TRANSITION, "unknown status: " + toStatus);
    }

    String sql;
    switch (toStatus) {
      case "ACCEPTED":
        sql = "UPDATE orders SET status='ACCEPTED', version=version+1, updated_at=now() " +
            "WHERE id = CAST(:id AS uuid) AND restaurant_id = CAST(:userId AS uuid) " +
            "AND status='PLACED' AND paid = TRUE";
        break;
      case "READY":
        sql = "UPDATE orders SET status='READY', version=version+1, updated_at=now() " +
            "WHERE id = CAST(:id AS uuid) AND restaurant_id = CAST(:userId AS uuid) " +
            "AND status='ACCEPTED'";
        break;
      case "PICKED_UP":
        // Advance from READY (not ACCEPTED); rider_id IS NULL cannot match a real rider id.
        sql = "UPDATE orders SET status='PICKED_UP', version=version+1, updated_at=now() " +
            "WHERE id = CAST(:id AS uuid) AND rider_id = CAST(:userId AS uuid) " +
            "AND status='READY'";
        break;
      case "DELIVERED":
        sql = "UPDATE orders SET status='DELIVERED', version=version+1, updated_at=now() " +
            "WHERE id = CAST(:id AS uuid) AND rider_id = CAST(:userId AS uuid) " +
            "AND status='PICKED_UP'";
        break;
      case "CANCELLED":
        sql = "UPDATE orders SET status='CANCELLED', version=version+1, updated_at=now() " +
            "WHERE id = CAST(:id AS uuid) AND customer_id = CAST(:userId AS uuid) " +
            "AND status IN ('PLACED', 'ACCEPTED', 'READY')";
        break;
      default:
        throw new WebException(ErrorCode.INVALID_TRANSITION, "unknown status: " + toStatus);
    }

    Integer rows = jdbc.update(sql,
        new MapSqlParameterSource().addValue("id", orderId).addValue("userId", userId));
    if (rows == null || rows == 0) {
      throw new WebException(ErrorCode.INVALID_TRANSITION,
          "transition rejected: order changed or guard not satisfied");
    }

    // Tell tracking subscribers about the status change — strictly after the
    // DB commit, so a connected SSE client never sees a state that wasn't persisted.
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronizationAdapter() {
          @Override
          public void afterCommit() {
            events.publishEvent(new OrderStatusChangedEvent(orderId, toStatus));
          }
        });

    if ("CANCELLED".equals(toStatus)) {
      // Publish within the same transaction (before commit) so the dispatch
      // listener expires any pending offer for this order atomically with the
      // cancellation, freeing the rider's capacity.
      events.publishEvent(new OrderCancelledEvent(orderId));
    }

    if ("READY".equals(toStatus)) {
      // Publish to the Redis dispatch stream strictly after the DB commit so a
      // crash never leaves a stream entry with no matching order row.
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronizationAdapter() {
            @Override
            public void afterCommit() {
              try {
                Map<String, String> payload = Map.of(
                    "orderId", orderId,
                    "restaurantId", order.restaurantId(),
                    "dropLat", String.valueOf(order.dropLat()),
                    "dropLng", String.valueOf(order.dropLng()));
                redis.opsForStream().add("dispatch:orders", payload);
              } catch (Exception e) {
                log.warn("failed to publish order {} to dispatch stream", orderId, e);
              }
            }
          });
    }
    return findById(orderId);
  }

  private static void requireUuid(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, field + " is required");
    }
    try {
      UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "invalid " + field);
    }
  }

  /** Why: Postgres timestamptz won't map straight to Instant via getObject(..., Instant.class); read a Timestamp and convert via epoch millis instead. */
  private static java.time.Instant toInstant(java.sql.ResultSet rs, String column) {
    try {
      java.sql.Timestamp ts = rs.getTimestamp(column);
      return ts == null ? null : ts.toInstant();
    } catch (java.sql.SQLException e) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "cannot read timestamptz column " + column);
    }
  }
}
