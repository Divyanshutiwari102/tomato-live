package com.rideapp.tracking;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.order.OrderService;
import com.rideapp.order.OrderStatusChangedEvent;
import com.rideapp.rider.RiderLocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationListener;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.http.MediaType;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;

/**
 * M5 live tracking: SSE subscribers of an order get a snapshot on connect and
 * then status / rider-location events with an ETA as the order moves. Status
 * updates are published only after the DB commit (OrderService publishes an
 * OrderStatusChangedEvent in after-commit synchronization); rider location
 * events are fanned out after a location ping lands in Redis. Heartbeats keep
 * idle connections alive and terminals (DELIVERED / CANCELLED) close them.
 */
@Service
public class TrackingService implements ApplicationListener<OrderStatusChangedEvent> {

  private static final Logger log = LoggerFactory.getLogger(TrackingService.class);

  // Same GEO key RiderLocationService writes rider pings to.
  static final String RIDER_LOCATIONS_KEY = RiderLocationService.LOCATIONS_KEY;

  private final OrderService orderService;
  private final RiderLocationService locationService;
  private final StringRedisTemplate redis;
  private final NamedParameterJdbcTemplate jdbc;
  private final ObjectMapper objectMapper;
  private final int etaSpeedKmh;

  // One set of open SSE emitters per order id; CopyOnWriteArraySet so the
  // heartbeat sweep iterates safely while request threads add/remove emitters.
  private final Map<String, Set<SseEmitter>> subscribers = new ConcurrentHashMap<>();

  private static final org.springframework.jdbc.core.RowMapper<OrderService.OrderRow> ORDER_MAPPER =
      (rs, rowNum) -> new OrderService.OrderRow(
          rs.getString("id"), rs.getString("customer_id"), rs.getString("restaurant_id"),
          rs.getString("rider_id"), rs.getString("status"), rs.getBigDecimal("total"),
          rs.getBoolean("paid"), rs.getString("idempotency_body_hash"),
          rs.getObject("drop_lat", Double.class), rs.getObject("drop_lng", Double.class),
          toInstant(rs, "created_at"), toInstant(rs, "updated_at"));

  public TrackingService(OrderService orderService, RiderLocationService locationService,
                         StringRedisTemplate redis, NamedParameterJdbcTemplate jdbc,
                         ObjectMapper objectMapper,
                         @Value("${tracking.eta-speed-kmh:20}") int etaSpeedKmh) {
    this.orderService = orderService;
    this.locationService = locationService;
    this.redis = redis;
    this.jdbc = jdbc;
    this.objectMapper = objectMapper;
    this.etaSpeedKmh = etaSpeedKmh;
  }

  /** Why: register an SSE subscriber for an order (its customer, or an admin) and send an immediate snapshot. */
  public SseEmitter subscribe(String orderId, Authentication authentication) {
    OrderService.OrderRow order = orderService.findById(orderId); // 404 if unknown
    String userId = authentication.getName();
    String role = roleOf(authentication);
    if (!"ADMIN".equals(role) && !order.customerId().equals(userId)) {
      throw new WebException(ErrorCode.FORBIDDEN,
          "only the order's customer or an admin can track this order");
    }
    SseEmitter emitter = new SseEmitter(); // no timeout: the app closes the stream explicitly
    subscribers.computeIfAbsent(orderId, key -> new CopyOnWriteArraySet<>()).add(emitter);
    emitter.onCompletion(() -> remove(orderId, emitter));
    emitter.onTimeout(() -> remove(orderId, emitter));
    emitter.onError(ex -> {
      log.warn("tracking stream failed for order {}", orderId, ex);
      remove(orderId, emitter);
    });
    sendSnapshot(emitter, order);
    boolean terminal = "DELIVERED".equals(order.status()) || "CANCELLED".equals(order.status());
    if (terminal) {
      // Connecting to an already-terminal order yields a stream that is already closed.
      emitter.complete();
    }
    return emitter;
  }

  /** Why: fan out a status change to every subscriber of the order, then close the streams when the order reaches a terminal state. Runs after the DB commit. */
  @Override
  public void onApplicationEvent(OrderStatusChangedEvent event) {
    Set<SseEmitter> emitters = subscribers.get(event.orderId());
    if (emitters == null || emitters.isEmpty()) {
      return; // nobody is tracking this order
    }
    OrderService.OrderRow order;
    try {
      order = orderService.findById(event.orderId());
    } catch (Exception e) {
      log.warn("cannot read order {} for a tracking update", event.orderId(), e);
      return;
    }
    String data = text(map(
        "order_id", order.id(),
        "status", order.status(),
        "rider_id", order.riderId(),
        "eta_seconds", etaSeconds(order)));
    boolean terminal = "DELIVERED".equals(event.status()) || "CANCELLED".equals(event.status());
    for (SseEmitter emitter : new ArrayList<>(emitters)) {
      if (!send(emitter, "status", data)) {
        remove(event.orderId(), emitter);
      }
    }
    if (terminal) {
      // The order reached a terminal state: close every tracking stream for it.
      for (SseEmitter emitter : new ArrayList<>(emitters)) {
        try {
          emitter.complete();
        } catch (Exception ignored) {
        }
      }
      subscribers.remove(event.orderId());
    }
  }

  /** Why: after a rider location ping lands in Redis, fan out the rider's latest position (with ETA) to the tracking subscribers of each order the rider is assigned to. */
  public void onRiderPing(String riderId) {
    Point rider = riderLocation(riderId);
    if (rider == null) {
      return;
    }
    List<OrderService.OrderRow> orders = jdbc.query(
        "SELECT id, customer_id, restaurant_id, rider_id, status, total, paid, " +
        "idempotency_body_hash, drop_lat, drop_lng, created_at, updated_at " +
        "FROM orders WHERE rider_id = CAST(:id AS uuid) AND status IN ('READY', 'PICKED_UP')",
        new MapSqlParameterSource().addValue("id", riderId), ORDER_MAPPER);
    for (OrderService.OrderRow order : orders) {
      Set<SseEmitter> emitters = subscribers.get(order.id());
      if (emitters == null || emitters.isEmpty()) {
        continue;
      }
      String data = text(map(
          "order_id", order.id(),
          "rider_id", riderId,
          "lat", rider.getY(),
          "lng", rider.getX(),
          "eta_seconds", etaSeconds(order)));
      for (SseEmitter emitter : new ArrayList<>(emitters)) {
        if (!send(emitter, "location", data)) {
          remove(order.id(), emitter);
        }
      }
    }
  }

  /** Why: send a comment heartbeat on every open SSE connection so proxies/load balancers do not drop idle streams. */
  @Scheduled(fixedDelayString = "${tracking.heartbeat-interval-seconds:15}",
      timeUnit = TimeUnit.SECONDS)
  public void heartbeat() {
    for (var entry : subscribers.entrySet()) {
      String orderId = entry.getKey();
      for (SseEmitter emitter : new ArrayList<>(entry.getValue())) {
        if (!sendComment(emitter)) {
          remove(orderId, emitter);
        }
      }
    }
  }

  /** Why: test hook — close all open tracking streams for an order so a test can read the stream contents. */
  public void completeForTesting(String orderId) {
    Set<SseEmitter> emitters = subscribers.remove(orderId);
    if (emitters == null) {
      return;
    }
    for (SseEmitter emitter : emitters) {
      try {
        emitter.complete();
      } catch (Exception ignored) {
      }
    }
  }

  /* ---------- sending ---------- */

  private void sendSnapshot(SseEmitter emitter, OrderService.OrderRow order) {
    String data = text(map(
        "order_id", order.id(),
        "status", order.status(),
        "rider_id", order.riderId(),
        "eta_seconds", etaSeconds(order),
        "rider", riderPoint(order.riderId()),
        "rider_online", order.riderId() != null && locationService.isOnline(order.riderId()),
        "restaurant", restaurantCoordinates(order.restaurantId()),
        "drop", dropCoordinates(order)));
    send(emitter, "snapshot", data);
  }

  private boolean send(SseEmitter emitter, String eventName, String data) {
    try {
      SseEmitter.SseEventBuilder builder = SseEmitter.event().name(eventName);
      if (data != null) {
        builder = builder.data(data, MediaType.APPLICATION_JSON);
      }
      emitter.send(builder.build());
      return true;
    } catch (Exception e) {
      log.debug("tracking send failed, dropping subscriber", e);
      return false;
    }
  }

  private boolean sendComment(SseEmitter emitter) {
    try {
      emitter.send(SseEmitter.event().comment("heartbeat").build());
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  /* ---------- data ---------- */

  /** Why: the rider's last known position from Redis GEO, null if the rider never pinged or Redis is down. */
  private Point riderLocation(String riderId) {
    if (riderId == null) {
      return null;
    }
    try {
      List<Point> positions = redis.opsForGeo().position(RIDER_LOCATIONS_KEY, riderId);
      if (positions == null || positions.isEmpty()) {
        return null;
      }
      return positions.get(0);
    } catch (Exception e) {
      log.warn("cannot read rider location from Redis for {}", riderId, e);
      return null;
    }
  }

  private Map<String, Object> riderPoint(String riderId) {
    Point rider = riderLocation(riderId);
    return rider == null ? null : Map.of("lat", rider.getY(), "lng", rider.getX());
  }

  private Map<String, Object> restaurantCoordinates(String restaurantId) {
    if (restaurantId == null) {
      return null;
    }
    try {
      return jdbc.queryForObject(
          "SELECT latitude AS lat, longitude AS lng FROM restaurants WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", restaurantId),
          (rs, rowNum) -> Map.of("lat", rs.getObject("lat", Double.class), "lng", rs.getObject("lng", Double.class)));
    } catch (EmptyResultDataAccessException e) {
      return null;
    }
  }

  private Map<String, Object> dropCoordinates(OrderService.OrderRow order) {
    if (order.dropLat() == null || order.dropLng() == null) {
      return null;
    }
    return Map.of("lat", order.dropLat(), "lng", order.dropLng());
  }

  /**
   * Why: ETA in seconds from haversine distance at an assumed constant speed.
   * Before pickup: rider -> restaurant -> drop. After pickup: rider -> drop.
   * Null when the inputs needed for the computation are not available.
   * Public so support/delays compute the same ETA the tracking stream shows.
   */
  public Double etaSeconds(OrderService.OrderRow order) {
    // Delivered: already there. Cancelled: no ETA meaningful.
    if ("DELIVERED".equals(order.status())) {
      return 0.0;
    }
    if ("CANCELLED".equals(order.status())) {
      return null;
    }
    Point rider = riderLocation(order.riderId());
    Double dropLat = order.dropLat();
    Double dropLng = order.dropLng();
    if (dropLat == null || dropLng == null) {
      return null;
    }
    Map<String, Object> restaurant = restaurantCoordinates(order.restaurantId());

    double km;
    if ("PICKED_UP".equals(order.status())) {
      if (rider == null) {
        return null;
      }
      km = haversineKm(rider.getY(), rider.getX(), dropLat, dropLng);
    } else {
      if (rider == null) {
        if (restaurant == null) {
          return null;
        }
        // No rider position yet: estimate from the restaurant to the drop.
        km = haversineKm((Double) restaurant.get("lat"), (Double) restaurant.get("lng"), dropLat, dropLng);
      } else if (restaurant == null) {
        return null;
      } else {
        km = haversineKm(rider.getY(), rider.getX(),
                (Double) restaurant.get("lat"), (Double) restaurant.get("lng"))
            + haversineKm((Double) restaurant.get("lat"), (Double) restaurant.get("lng"), dropLat, dropLng);
      }
    }
    if (etaSpeedKmh <= 0) {
      return null;
    }
    return km / etaSpeedKmh * 3600.0;
  }

  private static double haversineKm(double lat1, double lon1, double lat2, double lon2) {
    double toRad = Math.PI / 180.0;
    double dLat = (lat2 - lat1) * toRad;
    double dLon = (lon2 - lon1) * toRad;
    double a = Math.sin(dLat / 2.0) * Math.sin(dLat / 2.0)
        + Math.cos(lat1 * toRad) * Math.cos(lat2 * toRad)
        * Math.sin(dLon / 2.0) * Math.sin(dLon / 2.0);
    return 2.0 * 6371.0 * Math.asin(Math.min(1.0, Math.sqrt(a)));
  }

  @SuppressWarnings("unchecked")
  private static <K, V> Map<K, V> map(Object... entries) {
    if (entries.length % 2 != 0) {
      throw new IllegalArgumentException("map entries must come in key/value pairs");
    }
    Map<K, V> out = new LinkedHashMap<>();
    for (int i = 0; i < entries.length; i += 2) {
    out.put((K) entries[i], (V) entries[i + 1]);
    }
    return out;
  }

  private String text(Map<String, Object> data) {
    try {
      return objectMapper.writeValueAsString(data);
    } catch (Exception e) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "cannot serialize tracking event");
    }
  }

  private void remove(String orderId, SseEmitter emitter) {
    Set<SseEmitter> set = subscribers.get(orderId);
    if (set != null) {
      set.remove(emitter);
      if (set.isEmpty()) {
        subscribers.remove(orderId);
      }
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

  /** Why: role of the caller (ROLE_<role> authorities come from the JWT). */
  private static String roleOf(Authentication authentication) {
    return authentication.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .map(a -> a.startsWith("ROLE_") ? a.substring(5) : a)
        .findFirst().orElse(null);
  }
}
