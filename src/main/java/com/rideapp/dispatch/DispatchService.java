package com.rideapp.dispatch;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.order.OrderCancelledEvent;
import com.rideapp.order.OrderService;
import com.rideapp.rider.RiderLocationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.domain.geo.GeoLocation;
import org.springframework.data.redis.domain.geo.Metrics;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * M4 dispatch: offers READY orders to the nearest online rider with spare
 * capacity, one offer at a time. All assignment decisions are single
 * conditional PostgreSQL UPDATEs under row locks — never Java locks. Redis is
 * a best-effort cache/queue only: if Redis is down the request path still
 * works (offers are recorded in Postgres).
 *
 * Capacity is computed on demand under the rider row lock (SELECT ... FOR
 * UPDATE) as pending unexpired offers + orders in READY/PICKED_UP for that
 * rider, compared against capacity. There are no reserved_orders /
 * active_orders counter columns to leak or forget to release.
 */
@Service
public class DispatchService {

  private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

  static final String ORDERS_STREAM = "dispatch:orders";
  static final String GROUP = "dispatch:workers";
  static final String CONSUMER = "worker-" + java.util.UUID.randomUUID();
  static final String EXPIRY_KEY = "disp:expiry";
  static final String RETRY_KEY = "disp:retry";

  private static final int RETRY_DELAY_SECONDS = 10;

  private final OrderService orderService;
  private final NamedParameterJdbcTemplate jdbc;
  private final StringRedisTemplate redis;
  private final RiderLocationService locationService;

  private final int radiusKm;
  private final int ttlSeconds;

  // Spring context, used only to re-obtain the @Transactional proxy so that
  // re-offering from expireOffer runs through the proxy (a real transaction)
  // instead of a self-invocation that skips @Transactional. Injecting the bean
  // into itself directly is an unresolvable circular reference.
  private final ApplicationContext applicationContext;

  public record RiderRow(String id, int capacity) {}
  public record OfferRow(String offerId, String orderId, String riderId, String status) {}
  public record OrderRef(String id, String restaurantId, String riderId, String status) {}
  public record RestaurantLoc(Double lat, Double lng) {}

  private static final RowMapper<RiderRow> RIDER_MAPPER =
      (rs, rowNum) -> new RiderRow(rs.getString("id"), rs.getInt("capacity"));

  private static final RowMapper<OfferRow> OFFER_MAPPER =
      (rs, rowNum) -> new OfferRow(rs.getString("offer_id"), rs.getString("order_id"),
          rs.getString("rider_id"), rs.getString("status"));

  private static final RowMapper<OrderRef> ORDER_MAPPER =
      (rs, rowNum) -> new OrderRef(rs.getString("id"), rs.getString("restaurant_id"),
          rs.getString("rider_id"), rs.getString("status"));

  public DispatchService(OrderService orderService, NamedParameterJdbcTemplate jdbc,
                         StringRedisTemplate redis, RiderLocationService locationService,
                         ApplicationContext applicationContext,
                         @Value("${dispatch.radius-km:5}") int radiusKm,
                         @Value("${offer.ttl-seconds:30}") int ttlSeconds) {
    this.orderService = orderService;
    this.jdbc = jdbc;
    this.redis = redis;
    this.locationService = locationService;
    this.applicationContext = applicationContext;
    this.radiusKm = radiusKm;
    this.ttlSeconds = ttlSeconds;
  }

  /** Why: offer one READY order to the nearest online rider with spare capacity. */
  @Transactional
  public Optional<String> offerOrder(String orderId, Set<String> exclude) {
    // Lock the order row so concurrent offers for the same order are serialized
    // by the database row lock, not by any Java lock.
    OrderRef order = lockOrder(orderId);
    if (!"READY".equals(order.status()) || order.riderId() != null) {
      return Optional.empty();
    }

    // One pending offer per order at a time.
    Integer pending = jdbc.queryForObject(
        "SELECT count(1) FROM offers WHERE order_id = CAST(:id AS uuid) AND status = 'PENDING'",
        new MapSqlParameterSource().addValue("id", orderId), Integer.class);
    if (pending != null && pending > 0) {
      return Optional.empty();
    }

    RestaurantLoc pickup = pickupLocation(order.restaurantId());
    if (pickup == null) {
      return Optional.empty();
    }

    // Never re-offer a rider who already has an offer (any status) for this
    // order in this round.
    Set<String> offered = offeredRidersForOrder(orderId);

    for (String riderId : nearbyRiders(pickup.lng(), pickup.lat())) {
      if (exclude != null && exclude.contains(riderId)) {
        continue;
      }
      if (offered.contains(riderId)) {
        continue;
      }
      if (!locationService.isOnline(riderId)) {
        continue;
      }
      RiderRow rider = lockRider(riderId);
      if (rider == null) {
        continue;
      }
      // Capacity guard under the rider row lock: pending unexpired offers +
      // active orders (READY/PICKED_UP) for this rider must be below capacity.
      if (!hasCapacity(rider.id(), rider.capacity())) {
        continue;
      }
      String offerId = insertOffer(orderId, riderId);
      long expiresAt = Instant.now().getEpochSecond() + ttlSeconds;
      try {
        redis.opsForZSet().add(EXPIRY_KEY, offerId, (double) expiresAt);
      } catch (Exception e) {
        log.warn("failed to record expiry for offer {}", offerId, e);
      }
      return Optional.of(offerId);
    }

    // No available rider right now — retry after a backoff (Redis-only sweep,
    // Postgres is touched again only when there is due work).
    deferRetry(orderId);
    return Optional.empty();
  }

  /** Why: rider accepts an offer — sets rider_id only; the order stays READY
   *  and the rider moves it to PICKED_UP. Conditional UPDATEs, late accept 409,
   *  double accept 409. */
  @Transactional
  public String acceptOffer(String offerId, String riderId) {
    OfferRow offer;
    try {
      offer = jdbc.queryForObject(
          "SELECT offer_id, order_id, rider_id, status FROM offers WHERE offer_id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", offerId), OFFER_MAPPER);
    } catch (EmptyResultDataAccessException e) {
      throw new WebException(ErrorCode.RESOURCE_NOT_FOUND, "offer not found");
    }
    if (!riderId.equals(offer.riderId())) {
      throw new WebException(ErrorCode.FORBIDDEN, "offer is not for this rider");
    }

    int offerUpdated = jdbc.update(
        "UPDATE offers SET status = 'ACCEPTED' WHERE offer_id = CAST(:id AS uuid) " +
        "AND status = 'PENDING' AND expires_at > now()",
        new MapSqlParameterSource().addValue("id", offerId));
    if (offerUpdated == 0) {
      Boolean expired = jdbc.queryForObject(
          "SELECT expires_at <= now() FROM offers WHERE offer_id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", offerId), Boolean.class);
      if (Boolean.TRUE.equals(expired)) {
        throw new WebException(ErrorCode.LATE_ACCEPT, "offer has expired");
      }
      throw new WebException(ErrorCode.OFFER_EXPIRED, "offer is no longer pending");
    }

    // Only set rider_id — the order status stays READY until the rider picks up.
    int orderUpdated = jdbc.update(
        "UPDATE orders SET rider_id = CAST(:rider AS uuid), version = version + 1, updated_at = now() " +
        "WHERE id = CAST(:id AS uuid) AND status = 'READY' AND rider_id IS NULL",
        new MapSqlParameterSource().addValue("id", offer.orderId()).addValue("rider", riderId));
    if (orderUpdated == 0) {
      // Another rider was assigned first — roll back the whole transaction so the
      // offer silently reverts to PENDING in Postgres.
      throw new WebException(ErrorCode.ORDER_ALREADY_ASSIGNED, "order already assigned to another rider");
    }

    try {
      redis.opsForZSet().remove(EXPIRY_KEY, offerId);
    } catch (Exception e) {
      log.warn("failed to clear expiry for offer {}", offerId, e);
    }
    return offer.orderId();
  }

  /** Why: expire a lapsed PENDING offer and re-offer the order to the next
   *  rider (the lapsed rider is excluded). Runs in a real transaction via the
   *  proxy; the re-offer joins the same transaction so it sees the expiry. */
  @Transactional
  public void expireOffer(String offerId) {
    Integer flipped = jdbc.update(
        "UPDATE offers SET status = 'EXPIRED' WHERE offer_id = CAST(:id AS uuid) AND status = 'PENDING'",
        new MapSqlParameterSource().addValue("id", offerId));
    if (flipped == null || flipped == 0) {
      return;
    }
    OfferRow offer;
    try {
      offer = jdbc.queryForObject(
          "SELECT offer_id, order_id, rider_id, status FROM offers WHERE offer_id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", offerId), OFFER_MAPPER);
    } catch (EmptyResultDataAccessException e) {
      return;
    }
    try {
      redis.opsForZSet().remove(EXPIRY_KEY, offerId);
    } catch (Exception e) {
      log.warn("failed to clear expiry for offer {}", offerId, e);
    }

    OrderRef order;
    try {
      order = jdbc.queryForObject(
          "SELECT id, restaurant_id, rider_id, status FROM orders WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", offer.orderId()), ORDER_MAPPER);
    } catch (EmptyResultDataAccessException e) {
      return;
    }
    if (!"READY".equals(order.status()) || order.riderId() != null) {
      return;
    }
    // The lapsed rider stays out of this round; other nearby riders get a turn.
    // Go through the proxy so @Transactional applies (no self-invocation).
    applicationContext.getBean(DispatchService.class).offerOrder(order.id(), Set.of(offer.riderId()));
  }

  public List<OfferRow> pendingOffersForRider(String riderId) {
    return jdbc.query(
        "SELECT offer_id, order_id, rider_id, status FROM offers " +
        "WHERE rider_id = CAST(:id AS uuid) AND status = 'PENDING' AND expires_at > now() " +
        "ORDER BY offered_at",
        new MapSqlParameterSource().addValue("id", riderId), OFFER_MAPPER);
  }

  /** Why: when an order is cancelled, expire any pending offer for it in the
   *  same transaction (before commit) so the rider's capacity is freed
   *  atomically with the cancellation. */
  @TransactionalEventListener(classes = OrderCancelledEvent.class, phase = TransactionPhase.BEFORE_COMMIT)
  public void onOrderCancelled(OrderCancelledEvent event) {
    expireOffersForOrder(event.getOrderId());
  }

  /** Why: expire every pending offer for an order (used when an order is
   *  cancelled, in the same transaction as the cancellation). */
  public void expireOffersForOrder(String orderId) {
    List<OfferRow> offers = jdbc.query(
        "SELECT offer_id, order_id, rider_id, status FROM offers WHERE order_id = CAST(:id AS uuid) AND status = 'PENDING'",
        new MapSqlParameterSource().addValue("id", orderId), OFFER_MAPPER);
    for (OfferRow offer : offers) {
      expireOffer(offer.offerId());
    }
  }

  private void deferRetry(String orderId) {
    try {
      redis.opsForZSet().add(RETRY_KEY, orderId,
          (double) (Instant.now().getEpochSecond() + RETRY_DELAY_SECONDS));
    } catch (Exception e) {
      log.warn("failed to defer retry for {}", orderId, e);
    }
  }

  /** Why: after Redis data loss (or on startup), re-queue every READY order
   *  without a rider or a pending offer so dispatch can run again. One-time;
   *  not a periodic Postgres poll while idle. */
  public void requeueReadyOrders() {
    List<String> ids = jdbc.queryForList(
        "SELECT o.id FROM orders o " +
        "WHERE o.status = 'READY' AND o.rider_id IS NULL " +
        "AND NOT EXISTS (" +
        "  SELECT 1 FROM offers ofr WHERE ofr.order_id = o.id AND ofr.status = 'PENDING'" +
        ")",
        new MapSqlParameterSource(), String.class);
    for (String id : ids) {
      try {
        redis.opsForStream().add(ORDERS_STREAM,
            java.util.Map.of("orderId", id));
      } catch (Exception e) {
        log.warn("failed to re-queue order {}", id, e);
      }
    }
  }

  private RestaurantLoc pickupLocation(String restaurantId) {
    try {
      return jdbc.queryForObject(
          "SELECT latitude, longitude FROM restaurants WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", restaurantId),
          (rs, rowNum) -> new RestaurantLoc(rs.getObject("latitude", Double.class),
              rs.getObject("longitude", Double.class)));
    } catch (EmptyResultDataAccessException e) {
      return null;
    }
  }

  /** Why: closest riders first, within the configured radius. */
  private List<String> nearbyRiders(double lng, double lat) {
    try {
      Circle within = new Circle(new Point(lng, lat),
          new Distance(radiusKm, Metrics.KILOMETERS));
      @SuppressWarnings("unchecked")
      GeoResults<GeoLocation<String>> results = (GeoResults) redis.opsForGeo().radius(
          RiderLocationService.LOCATIONS_KEY, within,
          RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs().includeCoordinates());
      if (results == null) {
        return List.of();
      }
      record RiderDist(String riderId, double km) {}
      var byDistance = new ArrayList<RiderDist>();
      for (GeoResult<GeoLocation<String>> result : results) {
        GeoLocation<String> location = result.getContent();
        if (location == null || location.getName() == null || location.getPoint() == null) {
          continue;
        }
        var p = location.getPoint();
        byDistance.add(new RiderDist(location.getName(), haversineKm(lat, lng, p.getY(), p.getX())));
      }
      byDistance.sort((a, b) -> Double.compare(a.km(), b.km()));
      return byDistance.stream().map(RiderDist::riderId).toList();
    } catch (Exception e) {
      log.warn("failed to read rider locations from Redis", e);
      return List.of();
    }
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

  /** Why: lock one rider row and read its capacity under the lock. */
  private RiderRow lockRider(String riderId) {
    try {
      return jdbc.queryForObject(
          "SELECT id, capacity FROM riders WHERE id = CAST(:id AS uuid) FOR UPDATE",
          new MapSqlParameterSource().addValue("id", riderId), RIDER_MAPPER);
    } catch (EmptyResultDataAccessException e) {
      return null;
    }
  }

  /** Why: lock the order row so concurrent offers for the same order serialize. */
  private OrderRef lockOrder(String orderId) {
    try {
      return jdbc.queryForObject(
          "SELECT id, restaurant_id, rider_id, status FROM orders WHERE id = CAST(:id AS uuid) FOR UPDATE",
          new MapSqlParameterSource().addValue("id", orderId), ORDER_MAPPER);
    } catch (EmptyResultDataAccessException e) {
      throw new WebException(ErrorCode.RESOURCE_NOT_FOUND, "order not found");
    }
  }

  /** Why: riders who already have an offer (any status) for this order, so a
   *  round does not re-offer them. */
  private Set<String> offeredRidersForOrder(String orderId) {
    List<String> rows = jdbc.queryForList(
        "SELECT DISTINCT rider_id FROM offers WHERE order_id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), String.class);
    return rows == null ? Set.of() : Set.copyOf(rows);
  }

  /** Why: true when this rider has spare capacity under the row lock.
   *  Counts pending unexpired offers plus orders in READY/PICKED_UP. */
  private boolean hasCapacity(String riderId, int capacity) {
    MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", riderId);
    Integer reserved = jdbc.queryForObject(
        "SELECT count(1) FROM offers WHERE rider_id = CAST(:id AS uuid) " +
        "AND status = 'PENDING' AND expires_at > now()", params, Integer.class);
    Integer active = jdbc.queryForObject(
        "SELECT count(1) FROM orders WHERE rider_id = CAST(:id AS uuid) " +
        "AND status IN ('READY', 'PICKED_UP')", params, Integer.class);
    return (reserved == null ? 0 : reserved) + (active == null ? 0 : active) < capacity;
  }

  private String insertOffer(String orderId, String riderId) {
    String offerId = UUID.randomUUID().toString();
    long expiresAt = Instant.now().getEpochSecond() + ttlSeconds;
    jdbc.update(
        "INSERT INTO offers (offer_id, order_id, rider_id, offered_at, expires_at, status) " +
        "VALUES (CAST(:oid AS uuid), CAST(:id AS uuid), CAST(:rid AS uuid), now(), " +
        "to_timestamp(:expiresAt), 'PENDING')",
        new MapSqlParameterSource()
            .addValue("oid", offerId)
            .addValue("id", orderId)
            .addValue("rid", riderId)
            .addValue("expiresAt", expiresAt));
    return offerId;
  }
}
