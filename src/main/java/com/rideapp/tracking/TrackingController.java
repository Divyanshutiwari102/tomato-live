package com.rideapp.tracking;

import com.rideapp.tracking.TrackingService;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * M5: GET /api/orders/{id}/track — SSE live tracking, open only to the order's
 * customer or an admin. Sends a snapshot on connect, then status and rider
 * location events with an ETA; heartbeats keep the stream alive and the
 * stream closes on DELIVERED / CANCELLED.
 */
@Tag(name = "tracking")
@RestController
@RequestMapping("/api/orders")
public class TrackingController {

  private final TrackingService tracking;

  public TrackingController(TrackingService tracking) {
    this.tracking = tracking;
  }

  /** Why: server-sent events for live order tracking; access is gated by TrackingService to the order's customer or an admin. */
  @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter track(Authentication authentication, @PathVariable String id) {
    return tracking.subscribe(id, authentication);
  }
}
