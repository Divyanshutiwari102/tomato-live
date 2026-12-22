package com.rideapp.dispatch;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Skeleton scheduler: runs off the HTTP request threads on the app JVM.
 * Fixed-delay pick-and-offer loop plus the offer-TTL sweeper (DESIGN §3).
 * Crash recovery: reclaims unacked stream entries with XAUTOCLAIM and sweeps
 * stale OFFERED orders back to CREATED. Method bodies are empty until the
 * dispatch feature is implemented.
 */
@Component
public class DispatchScheduler {

  private final DispatchService dispatchService;

  public DispatchScheduler(DispatchService dispatchService) {
    this.dispatchService = dispatchService;
  }

  @Scheduled(fixedDelayString = "${dispatch.schedule.delay-seconds:5}")
  public void pickAndOffer() {
    // DispatchService does not currently expose an offerNextOrders() method.
    // Keep the scheduled hook until the dispatch operation is implemented.
  }

  @Scheduled(fixedDelayString = "${dispatch.schedule.sweep-seconds:30}")
  public void sweepExpiredOffers() {
    // Skeleton: UPDATE orders SET status='CREATED', rider_id=NULL, offered_at=NULL
    //   WHERE status='OFFERED' AND offered_at + :ttl < now()
  }
}
