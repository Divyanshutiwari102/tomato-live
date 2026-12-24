package com.rideapp.dispatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.StreamReadOptions;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M4 scheduled dispatcher — runs on app JVM threads, never inside an HTTP
 * request. Drains dispatch:orders (consumer group with manual ack: a message
 * that crashes mid-processing stays unacked and is retried via XAUTOCLAIM),
 * and retries orders deferred because no rider was available right then.
 *
 * Queue reliability:
 *   - ack an entry only after it is processed successfully (failure leaves it
 *     unacked for redelivery),
 *   - reclaim unacked entries with XAUTOCLAIM so crashed/in-flight messages are
 *     retried,
 *   - recreate the consumer group when it is missing (NOGROUP, e.g. after Redis
 *     data loss),
 *   - on startup (and after Redis data loss, detected via NOGROUP) re-queue all
 *     READY orders without a rider or pending offer.
 * Redis is the only thing these sweeps touch; never idle Postgres polling.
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
    ensureGroup();
    // One-time re-queue of READY orders on startup / after Redis data loss.
    // Not a periodic poll — runs once when the app comes up.
    dispatch.requeueReadyOrders();
  }

  /** Why: turn new READY orders into rider offers; ack only after success. */
  @Scheduled(fixedDelayString = "${dispatch.drain-interval-milliseconds:500}")
  public void drainOrders() {
    try {
      List<MapRecord<String, Object, Object>> batch = new ArrayList<>();
      batch.addAll(readNew());
      batch.addAll(claimUnacked());

      for (MapRecord<String, Object, Object> record : batch) {
        String id = recordId(record);
        String orderId = orderIdOf(record);
        try {
          if (orderId != null) {
            dispatch.offerOrder(orderId, null);
          }
          // Ack only after success. A failure leaves the entry unacked so it is
          // redelivered (or reclaimed by the next XAUTOCLAIM sweep).
          acknowledge(id);
        } catch (Exception e) {
          log.warn("offer failed for {}, left unacked for redelivery", orderId, e);
        }
      }
    } catch (Exception e) {
      if (isNoGroup(e)) {
        // Consumer group missing (e.g. Redis was flushed): recreate it and
        // re-queue READY orders so nothing is lost.
        ensureGroup();
        dispatch.requeueReadyOrders();
      } else {
        log.warn("orders stream drain failed", e);
      }
    }
  }

  /** Why: retry deferred orders once the backoff passed — Redis only, no idle Postgres polling. */
  @Scheduled(fixedDelayString = "${dispatch.retry-sweep-interval-seconds:10}")
  public void retryDeferred() {
    long now = java.time.Instant.now().getEpochSecond();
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

  /** New stream entries never yet delivered to any consumer. */
  private List<MapRecord<String, Object, Object>> readNew() {
    try {
      return redis.opsForStream()
          .read(Consumer.from(DispatchService.GROUP, DispatchService.CONSUMER),
              StreamReadOptions.empty().count(10),
              StreamOffset.create(DispatchService.ORDERS_STREAM, ReadOffset.lastConsumed()));
    } catch (Exception e) {
      // Surface NOGroup so drain can recreate the group.
      throw e;
    }
  }

  /** Unacked entries idle long enough to be presumed stuck (crashed consumer). */
  private List<MapRecord<String, Object, Object>> claimUnacked() {
    try {
      return redis.opsForStream()
          .claim(DispatchService.ORDERS_STREAM, DispatchService.GROUP, DispatchService.CONSUMER,
              Duration.ofSeconds(30));
    } catch (Exception e) {
      log.warn("stream claim failed", e);
      return List.of();
    }
  }

  private String recordId(MapRecord<String, Object, Object> record) {
    return record.getId().getValue();
  }

  private String orderIdOf(MapRecord<String, Object, Object> record) {
    Map<Object, Object> entry = (Map<Object, Object>) record.getValue();
    return entry == null ? null : String.valueOf(entry.get("orderId"));
  }

  private void acknowledge(String id) {
    try {
      redis.opsForStream().acknowledge(DispatchService.ORDERS_STREAM,
          DispatchService.GROUP, id);
    } catch (Exception e) {
      log.warn("failed to ack stream entry {}", id, e);
    }
  }

  private void ensureGroup() {
    try {
      redis.opsForStream().createGroup(DispatchService.ORDERS_STREAM,
          DispatchService.GROUP);
    } catch (Exception e) {
      // BUSYGROUP = group already exists (normal on restart). NOGroup means the
      // stream key was missing; READY orders are re-queued separately.
      log.debug("dispatch group status: {}", e.getMessage());
    }
  }

  private static boolean isNoGroup(Throwable t) {
    while (t != null) {
      String message = t.getMessage();
      if (message != null && message.contains("NOGROUP")) {
        return true;
      }
      t = t.getCause();
    }
    return false;
  }
}
