package com.rideapp.rider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * M3: rider location pings go to Redis only — GEOADD for radius search and a
 * last-seen sorted set for offline detection. Zero Postgres writes per ping,
 * so idle riders never touch the database. Redis failures never fail the ping.
 */
@Service
public class RiderLocationService {

  private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);

  public static final String LOCATIONS_KEY = "rider:locations";
  static final String LAST_SEEN_KEY = "rider:last-seen";

  private static final long OFFLINE_AFTER_SECONDS = 60;

  private final StringRedisTemplate redis;

  public RiderLocationService(StringRedisTemplate redis) {
    this.redis = redis;
  }

  /** Why: record one rider ping — best effort; Redis must never fail the request. */
  public void ping(String riderId, double lat, double lng) {
    try {
      redis.opsForGeo().add(LOCATIONS_KEY, new Point(lng, lat), riderId);
      redis.opsForZSet().add(LAST_SEEN_KEY, riderId, (double) Instant.now().getEpochSecond());
    } catch (Exception e) {
      log.warn("failed to record location for rider {}", riderId, e);
    }
  }

  /** Why: latest ping epoch seconds for a rider, null if it never pinged or Redis is down. */
  public Long lastSeenEpoch(String riderId) {
    try {
      Double score = redis.opsForZSet().score(LAST_SEEN_KEY, riderId);
      return score == null ? null : score.longValue();
    } catch (Exception e) {
      log.warn("failed to read last-seen for rider {}", riderId, e);
      return null;
    }
  }

  /** Why: true only when the rider pinged within the 60s offline window. */
  public boolean isOnline(String riderId) {
    Long seen = lastSeenEpoch(riderId);
    return seen != null && (Instant.now().getEpochSecond() - seen) <= OFFLINE_AFTER_SECONDS;
  }

  /** Why: last known rider position (lat/lng) from Redis GEO, null if never pinged or Redis is down. */
  public Point position(String riderId) {
    if (riderId == null) {
      return null;
    }
    try {
      List<Point> positions = redis.opsForGeo().position(LOCATIONS_KEY, riderId);
      if (positions == null || positions.isEmpty()) {
        return null;
      }
      return positions.get(0);
    } catch (Exception e) {
      log.warn("failed to read position for rider {}", riderId, e);
      return null;
    }
  }
}
