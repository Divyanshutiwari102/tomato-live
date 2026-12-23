package com.rideapp.order;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import io.swagger.v3.oas.annotations.tags.Tag;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Order contract endpoints (M2, implemented):
 *   POST   /api/orders            customer only, Idempotency-Key required, creates PLACED order
 *   GET    /api/orders/{id}       order participant or admin
 *   POST   /api/orders/{id}/status role- and owner-gated conditional transition
 * Dispatch (offering) is intentionally not built yet (M4).
 *
 * The create body accepts both snake_case and camelCase field names
 * (restaurant_id / restaurantId, drop_lat / dropLng, drop_lng / dropLng, or a
 * nested drop {lat, lng}), items as a JSON array or a string, and an optional
 * total that is computed from items price*qty when omitted. Amounts are
 * decimal (stored as NUMERIC).
 */
@Tag(name = "order")
@Validated
@RestController
@RequestMapping("/api/orders")
public class OrderController {

  public record OrderResponse(String id, String status, BigDecimal total) {}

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
    Map<String, Object> raw = parseBodyAsMap(body);
    normalizeAliases(raw);

    String restaurantId = asString(raw.get("restaurantId"));
    if (restaurantId == null || restaurantId.isBlank()) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "restaurant_id is required");
    }
    requireUuid(restaurantId, "restaurant_id");
    // The FK only guarantees a user row; confirm it really is a restaurant.
    String restaurantRole;
    try {
      restaurantRole = jdbc.queryForObject(
          "SELECT role FROM app_users WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", restaurantId), String.class);
    } catch (EmptyResultDataAccessException e) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "unknown restaurant_id");
    }
    if (!"RESTAURANT".equals(restaurantRole)) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "restaurant_id must be a restaurant");
    }

    Object itemsObj = raw.get("items");
    BigDecimal total = resolveTotal(raw, itemsObj);
    String items = itemsAsString(itemsObj);
    Double dropLat = asDouble(raw.get("dropLat"));
    Double dropLng = asDouble(raw.get("dropLng"));

    String bodyHash = sha256Hex(body);
    var order = orderService.create(userId, restaurantId, items, total,
        dropLat, dropLng, idempotencyKey, bodyHash);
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

  private Map<String, Object> parseBodyAsMap(byte[] body) {
    try {
      @SuppressWarnings("unchecked")
      Map<String, Object> raw = objectMapper.readValue(body, Map.class);
      if (raw == null) {
        throw new WebException(ErrorCode.VALIDATION_FAILED, "malformed request body");
      }
      return raw;
    } catch (WebException e) {
      throw e;
    } catch (Exception e) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "malformed request body");
    }
  }

  /** Why: accept snake_case and camelCase field names interchangeably (camelCase wins if both present). */
  private static void normalizeAliases(Map<String, Object> raw) {
    putIfAbsent(raw, "restaurantId", raw.get("restaurant_id"));
    putIfAbsent(raw, "dropLat", raw.get("drop_lat"));
    putIfAbsent(raw, "dropLng", raw.get("drop_lng"));
    // Or a nested drop {lat, lng} object.
    if ((raw.get("dropLat") == null || raw.get("dropLng") == null)
        && raw.get("drop") instanceof Map) {
      @SuppressWarnings("unchecked")
      Map<String, Object> drop = (Map<String, Object>) raw.get("drop");
      if (raw.get("dropLat") == null) {
        putIfAbsent(raw, "dropLat", drop.get("lat"));
      }
      if (raw.get("dropLng") == null) {
        putIfAbsent(raw, "dropLng", drop.get("lng"));
      }
    }
  }

  private static void putIfAbsent(Map<String, Object> m, String key, Object value) {
    if (value != null && !m.containsKey(key)) {
      m.put(key, value);
    }
  }

  /** Why: total is optional; when omitted it is computed from items price*qty. */
  private BigDecimal resolveTotal(Map<String, Object> raw, Object itemsObj) {
    Object totalObj = raw.get("total");
    if (totalObj != null) {
      return toBigDecimal(totalObj);
    }
    if (itemsObj == null) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "total is required");
    }
    BigDecimal sum = computeItemsTotal(itemsObj);
    if (sum == null) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "total is required");
    }
    return sum;
  }

  private BigDecimal computeItemsTotal(Object itemsObj) {
    if (itemsObj instanceof String) {
      try {
        return computeItemsTotal(objectMapper.readValue((String) itemsObj, Object.class));
      } catch (Exception e) {
        return null;
      }
    }
    if (itemsObj instanceof List) {
      BigDecimal sum = BigDecimal.ZERO;
      boolean priced = false;
      for (Object o : (List<?>) itemsObj) {
        if (o instanceof Map) {
          @SuppressWarnings("unchecked")
          Map<String, Object> item = (Map<String, Object>) o;
          BigDecimal price = toBigDecimal(item.get("price"));
          BigDecimal qty = toBigDecimal(item.get("qty"));
          if (price != null && qty != null) {
            sum = sum.add(price.multiply(qty));
            priced = true;
          }
        }
      }
      return priced ? sum : null;
    }
    return null;
  }

  /** Why: store items verbatim (array serialized to JSON, or the string as-is). */
  private String itemsAsString(Object itemsObj) {
    if (itemsObj == null) {
      return null;
    }
    if (itemsObj instanceof String) {
      return (String) itemsObj;
    }
    try {
      return objectMapper.writeValueAsString(itemsObj);
    } catch (Exception e) {
      return String.valueOf(itemsObj);
    }
  }

  private static BigDecimal toBigDecimal(Object value) {
    if (value == null) {
      return null;
    }
    if (value instanceof BigDecimal) {
      return (BigDecimal) value;
    }
    try {
      return new BigDecimal(value.toString());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Double asDouble(Object value) {
    if (value == null) {
      return null;
    }
    BigDecimal bd = toBigDecimal(value);
    return bd == null ? null : bd.doubleValue();
  }

  private static String asString(Object value) {
    return value == null ? null : value.toString();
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
