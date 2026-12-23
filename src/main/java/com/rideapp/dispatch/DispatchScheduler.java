package com.rideapp.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M4 scheduled dispatcher — runs on app JVM threads, never inside an HTTP
 * request. Drains dispatch:orders (consumer group with manual ack: a message
 * that crashes mid-processing stays unacked and is redelivered on the next
 * sweep — self-healing recovery without XAUTOCLAIM complexity for a single
 * consumer), and retries orders deferred because no rider was available right
 * then. Redis is the only thing these sweeps touch; never idle Postgres polling.
 */
@ConditionalOnProperty(name = "dispatch.enabled", havingValue = "true", matchIfMissing = true)
@Component
public class DispatchScheduler {

  private static final Logger log = LoggerFactory.getLogger(DispatchScheduler.class);

  private final DispatchService dispatch;
  private final StringRedisTemplate redis;

  public DispatchScheduler(DispatchService dispatch, StringRedisTemplate redis) {
    this.dispatch = dispatch;
    this.redis = redis;
  }

  @PostConstruct
  void init() {
    try {
      redis.opsForStream().createGroup(DispatchService.ORDERS_STREAM, DispatchService.GROUP);
    } catch (Exception e) {
      // Group already exists — normal on restart.
    }
  }

  /** Why: turn new READY orders into rider offers; unacked messages redeliver after a crash. */
  @Scheduled(fixedDelayString = "${dispatch.drain-interval-milliseconds:500}")
  public void drainOrders() {
    try {
      List<MapRecord<String, Object, Object>> batch = redis.opsForStream()
          .read(Consumer.from(DispatchService.GROUP, DispatchService.CONSUMER),
              StreamReadOptions.empty(),
              StreamOffset.create(DispatchService.ORDERS_STREAM, ReadOffset.lastConsumed()));
      for (MapRecord<String, Object, Object> record : batch) {
        String id = record.getId().getValue();
        @SuppressWarnings("unchecked")
        Map<Object, Object> entry = (Map<Object, Object>) record.getValue();
        String orderId = entry == null ? null : String.valueOf(entry.get("orderId"));
        try {
          if (orderId != null) {
            dispatch.offerOrder(orderId, null);
          }
        } finally {
          try {
            redis.opsForStream().acknowledge(DispatchService.ORDERS_STREAM,
                DispatchService.GROUP, id);
          } catch (Exception e) {
            log.warn("failed to ack stream entry {}", id, e);
          }
        }
      }
    } catch (Exception e) {
      log.warn("orders stream drain failed", e);
    }
  }

  /** Why: retry deferred orders once the backoff passed — Postgres only when there is due work. */
  @Scheduled(fixedDelayString = "${dispatch.retry-sweep-interval-seconds:10}")
  public void retryDeferred() {
    long now = Instant.now().getEpochSecond();
    Set<String> due;
    try {
      due = redis.opsForZSet().rangeByScore(DispatchService.RETRY_KEY, 0, now);
    } catch (Exception e) {
      log.warn("retry sweep failed to read Redis", e);
      return;
    }
    if (due == null || due.isEmpty()) {
      return;
    }
    for (String orderId : due) {
      try {
        redis.opsForZSet().remove(DispatchService.RETRY_KEY, orderId);
      } catch (Exception e) {
        log.warn("failed to clear retry marker for {}", orderId, e);
      }
      try {
        dispatch.offerOrder(orderId, null);
      } catch (Exception e) {
        log.warn("re-dispatch failed for {}", orderId, e);
      }
    }
  }
}
