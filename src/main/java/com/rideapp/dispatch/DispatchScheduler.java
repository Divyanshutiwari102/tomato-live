package com.rideapp.dispatch;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisStreamCommands.XClaimOptions;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.StreamReadOptions;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * M4 scheduled dispatcher — runs on app JVM threads, never inside an HTTP
 * request. Drains dispatch:orders (consumer group with manual ack: a message
 * that crashes mid-processing stays unacked and is retried via XPENDING + XCLAIM),
 * and retries orders deferred because no rider was available right then.
 *
 * Queue reliability:
 *   - ack an entry only after it is processed successfully (failure leaves it
 *     unacked for redelivery),
 *   - reclaim unacked entries idle over claimIdleSeconds with XPENDING + XCLAIM
 *     so crashed/in-flight messages are retried,
 *   - recreate the consumer group when it is missing (NOGROUP, e.g. after Redis
 *     data loss),
 *   - on startup (and after Redis data loss, detected via NOGROUP) expire stale
 *     PENDING offers, rebuild the expiry set and re-queue all READY orders
 *     without a rider or pending offer.
 * Redis is the only thing these sweeps touch; never idle Postgres polling.
 */
@ConditionalOnProperty(name = "dispatch.enabled", havingValue = "true", matchIfMissing = true)
@Component
public class DispatchScheduler {

  private static final Logger log = LoggerFactory.getLogger(DispatchScheduler.class);

  private final DispatchService dispatch;
  private final StringRedisTemplate redis;
  private final long claimIdleSeconds;

  public DispatchScheduler(DispatchService dispatch, StringRedisTemplate redis,
                           @Value("${dispatch.claim-idle-seconds:30}") long claimIdleSeconds) {
    this.dispatch = dispatch;
    this.redis = redis;
    this.claimIdleSeconds = claimIdleSeconds;
  }

  @PostConstruct
  void init() {
    ensureGroup();
    // One-time recovery on startup / after Redis data loss: expire stale
    // PENDING offers, rebuild the expiry set, then re-queue READY orders.
    // Not a periodic poll — runs once when the app comes up.
    dispatch.recoverAfterRedisDataLoss();
  }

  /** Why: turn new READY orders into rider offers; ack only after success. */
  @Scheduled(fixedDelayString = "${dispatch.drain-interval-milliseconds:500}")
  public void drainOrders() {
    try {
      drainStream(ReadOffset.lastConsumed());
    } catch (Exception e) {
      if (isNoGroup(e)) {
        // Consumer group missing (e.g. Redis was flushed): one-time recovery —
        // (re)create the group first (seeding the stream when Redis 7 requires
        // it), then re-queue READY orders: entries land in the stream after the
        // group exists so the tail sweep right below delivers them.
        log.warn("NOGROUP detected, recovering dispatch state");
        ensureGroup();
        dispatch.recoverAfterRedisDataLoss();
        try {
          drainStream(ReadOffset.lastConsumed());
        } catch (Exception ex) {
          // If the drain still fails, the next sweep retries recovery.
          log.warn("failed to drain re-queued orders, will retry on next sweep", ex);
        }
      } else {
        log.warn("orders stream drain failed", e);
      }
    }
  }

  /** Why: read one batch of stream entries at the given offset and offer each
   *  order, acking only after success. */
  private void drainStream(ReadOffset readOffset) {
    List<MapRecord<String, Object, Object>> batch = new ArrayList<>();
    batch.addAll(readNew(readOffset));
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
      } catch (WebException e) {
        if (e.code() == ErrorCode.RESOURCE_NOT_FOUND) {
          // The order no longer exists (never created or already deleted). Ack
          // and drop the entry instead of leaving it unacked, where it would be
          // redelivered (and reclaimed) forever as a poison message.
          log.warn("dropping stream entry {} for unknown order {}", id, orderId);
          acknowledge(id);
        } else {
          log.warn("offer failed for {}, left unacked for redelivery", orderId, e);
        }
      } catch (Exception e) {
        log.warn("offer failed for {}, left unacked for redelivery", orderId, e);
      }
    }
  }

  /** New stream entries never yet delivered to any consumer, read from the
   *  given offset (tail for normal operation and recovery). */
  private List<MapRecord<String, Object, Object>> readNew(ReadOffset readOffset) {
    try {
      return redis.opsForStream()
          .read(Consumer.from(DispatchService.GROUP, DispatchService.CONSUMER),
              StreamReadOptions.empty().count(10),
              StreamOffset.create(DispatchService.ORDERS_STREAM, readOffset));
    } catch (Exception e) {
      // Surface NOGroup so drain can recreate the group.
      throw e;
    }
  }

  /** Why: retry deferred orders once the backoff passed — Redis only, no idle Postgres polling. */
  @Scheduled(fixedDelayString = "${dispatch.retry-sweep-interval-seconds:10}",
      timeUnit = TimeUnit.SECONDS)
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

  /** Unacked entries idle over claimIdleSeconds: list them with XPENDING, then
   *  XCLAIM only the stale ones by message ID so they are redelivered. */
  private List<MapRecord<String, Object, Object>> claimUnacked() {
    try {
      PendingMessages pending = redis.opsForStream()
          .pending(DispatchService.ORDERS_STREAM, DispatchService.GROUP,
              Range.unbounded(), 1000);
      List<RecordId> staleIds = new ArrayList<>();
      for (PendingMessage msg : pending) {
        Duration idle = msg.getElapsedTimeSinceLastDelivery();
        if (idle != null && idle.getSeconds() >= claimIdleSeconds) {
          staleIds.add(msg.getId());
        }
      }
      if (staleIds.isEmpty()) {
        return List.of();
      }
      XClaimOptions options = XClaimOptions.minIdle(Duration.ofSeconds(claimIdleSeconds))
          .ids(staleIds);
      return redis.opsForStream()
          .claim(DispatchService.ORDERS_STREAM, DispatchService.GROUP, DispatchService.CONSUMER,
              options);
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
      if (e.getMessage() == null || !e.getMessage().contains("requires the key to exist")) {
        // BUSYGROUP = group already exists (normal on restart).
        log.debug("dispatch group status: {}", e.getMessage());
        return;
      }
      // Redis 7: XGROUP CREATE requires the stream key to exist (MKSTREAM), so
      // seed the stream, create the group, then drop the seed entry.
      RecordId seed = redis.opsForStream().add(DispatchService.ORDERS_STREAM,
          Map.of("__seed", "1"));
      try {
        redis.opsForStream().createGroup(DispatchService.ORDERS_STREAM,
            DispatchService.GROUP);
      } catch (Exception ex) {
        log.debug("dispatch group status: {}", ex.getMessage());
        return;
      }
      redis.opsForStream().delete(DispatchService.ORDERS_STREAM, seed);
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
