package com.rideapp.order;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import io.swagger.v3.oas.annotations.tags.Tag;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;

/**
 * Order contract endpoints (M2, implemented):
 *   POST   /api/orders            customer only, Idempotency-Key required, creates PLACED order
 *   GET    /api/orders/{id}       order participant or admin
 *   POST   /api/orders/{id}/status role- and owner-gated conditional transition
 * Dispatch (offering) is intentionally not built yet (M4).
 */
@Tag(name = "order")
@Validated
@RestController
@RequestMapping("/api/orders")
public class OrderController {

  public record CreateOrderRequest(String restaurantId, String items, Integer total,
                                   Double dropLat, Double dropLng) {}

  public record OrderResponse(String id, String status, Integer total) {}

  private final OrderService orderService;
  private final NamedParameterJdbcTemplate jdbc;
  private final ObjectMapper objectMapper;

  public OrderController(OrderService orderService, NamedParameterJdbcTemplate jdbc,
                         ObjectMapper objectMapper) {
    this.orderService = orderService;
    this.jdbc = jdbc;
    this.objectMapper = objectMapper;
  }

  @PostMapping
  public ResponseEntity<OrderResponse> create(Authentication authentication,
                                              @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                              @RequestBody byte[] body) {
    String userId = authentication.getName();
    if (!"CUSTOMER".equals(roleOf(authentication))) {
      throw new WebException(ErrorCode.FORBIDDEN, "only customers can create orders");
    }
    CreateOrderRequest req = parseBody(body);
    if (req.restaurantId() == null || req.restaurantId().isBlank()) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "restaurant_id is required");
    }
    if (req.total() == null || req.total() < 0) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "total is required");
    }
    // The FK only guarantees a user row; confirm it really is a restaurant.
    String restaurantRole;
    try {
      restaurantRole = jdbc.queryForObject(
          "SELECT role FROM app_users WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", req.restaurantId()), String.class);
    } catch (EmptyResultDataAccessException e) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "unknown restaurant_id");
    }
    if (!"RESTAURANT".equals(restaurantRole)) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "restaurant_id must be a restaurant");
    }
    String bodyHash = sha256Hex(body);
    var order = orderService.create(userId, req.restaurantId(), req.items(), req.total(),
        req.dropLat(), req.dropLng(), idempotencyKey, bodyHash);
    return ResponseEntity.status(201).body(new OrderResponse(order.id(), order.status(), order.total()));
  }

  @GetMapping("/{id}")
  public ResponseEntity<OrderResponse> get(Authentication authentication, @PathVariable String id) {
    String userId = authentication.getName();
    String role = roleOf(authentication);
    var order = orderService.findById(id); // 404 if missing
    boolean mayView = "ADMIN".equals(role)
        || order.customerId().equals(userId)
        || (order.restaurantId() != null && order.restaurantId().equals(userId))
        || (order.riderId() != null && order.riderId().equals(userId));
    if (!mayView) {
      throw new WebException(ErrorCode.FORBIDDEN, "you are not a participant of this order");
    }
    return ResponseEntity.ok(new OrderResponse(order.id(), order.status(), order.total()));
  }

  @PostMapping("/{id}/status")
  public ResponseEntity<OrderResponse> status(Authentication authentication, @PathVariable String id,
                                              @RequestBody Map<String, String> body) {
    String userId = authentication.getName();
    String toStatus = body == null ? null : body.get("status");
    if (toStatus == null || toStatus.isBlank()) {
      throw new WebException(ErrorCode.MISSING_PARAMETER, "status is required");
    }
    var order = orderService.transition(id, userId, roleOf(authentication), toStatus);
    return ResponseEntity.ok(new OrderResponse(order.id(), order.status(), order.total()));
  }

  private CreateOrderRequest parseBody(byte[] body) {
    try {
      return objectMapper.readValue(body, CreateOrderRequest.class);
    } catch (Exception e) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "malformed request body");
    }
  }

  /** Why: SHA-256 of the raw request body; stored so the idempotency check can detect a different body under the same key. */
  private static String sha256Hex(byte[] bytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return Base64.getEncoder().encodeToString(digest.digest(bytes));
    } catch (Exception e) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "cannot hash request body");
    }
  }

  /** Why: role of the caller (ROLE_<role> authorities come from the JWT). */
  private static String roleOf(Authentication authentication) {
    return authentication.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .findFirst()
        .map(a -> a.startsWith("ROLE_") ? a.substring(5) : a)
        .orElseThrow(() -> new WebException(ErrorCode.FORBIDDEN, "caller has no role"));
  }
}
