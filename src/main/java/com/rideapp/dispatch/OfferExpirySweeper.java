package com.rideapp.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * M4: sweeps the expiry sorted set — marks lapsed PENDING offers EXPIRED,
 * releases their rider reservation, and retries the order with the remaining
 * riders. Runs off request threads, never polls Postgres when idle.
 */
@ConditionalOnProperty(name = "dispatch.enabled", havingValue = "true", matchIfMissing = true)
@Component
public class OfferExpirySweeper {

  private static final Logger log = LoggerFactory.getLogger(OfferExpirySweeper.class);

  private final StringRedisTemplate redis;
  private final DispatchService dispatch;

  public OfferExpirySweeper(StringRedisTemplate redis, DispatchService dispatch) {
    this.redis = redis;
    this.dispatch = dispatch;
  }

  /** Why: expire offers whose ttl passed and hand the order to another rider. */
  @Scheduled(fixedDelayString = "${dispatch.expiry-sweep-interval-seconds:5}",
      timeUnit = TimeUnit.SECONDS)
  public void sweep() {
    long now = java.time.Instant.now().getEpochSecond();
    Set<String> expired = redis.opsForZSet().rangeByScore(DispatchService.EXPIRY_KEY, 0, now);
    if (expired == null || expired.isEmpty()) {
      return;
    }
    for (String offerId : expired) {
      try {
        dispatch.expireOffer(offerId);
      } catch (Exception e) {
        log.warn("offer expiry failed for {}", offerId, e);
      }
    }
  }
}
