package com.rideapp.dispatch;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.tracking.TrackingService;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * M4: rider-side dispatch endpoints.
 *   GET    /api/riders/{id}/offers    pending offers for this rider
 *   POST   /api/riders/{id}/offers/{offerId}/accept  accept one offer (30s TTL)
 * A rider can only touch their own offers.
 */
@Tag(name = "dispatch")
@RestController
@RequestMapping("/api/riders")
public class DispatchController {

  public record OfferSummary(String offer_id, String order_id) {}
  public record OffersResponse(List<OfferSummary> offers) {}

  private final DispatchService dispatch;
  private final TrackingService tracking;

  public DispatchController(DispatchService dispatch, TrackingService tracking) {
    this.dispatch = dispatch;
    this.tracking = tracking;
  }

  @GetMapping("/{id}/offers")
  public ResponseEntity<OffersResponse> offers(Authentication authentication, @PathVariable String id) {
    requireRiderOwns(authentication, id);
    requireUuid(id, "rider_id");
    List<DispatchService.OfferRow> rows = dispatch.pendingOffersForRider(id);
    List<OfferSummary> summaries = rows.stream()
        .map(row -> new OfferSummary(row.offerId(), row.orderId()))
        .toList();
    return ResponseEntity.ok(new OffersResponse(summaries));
  }

  @PostMapping("/{id}/offers/{offerId}/accept")
  public ResponseEntity<Void> accept(Authentication authentication,
                                     @PathVariable String id,
                                     @PathVariable String offerId) {
    requireRiderOwns(authentication, id);
    requireUuid(id, "rider_id");
    requireUuid(offerId, "offer_id");
    String orderId = dispatch.acceptOffer(offerId, id);
    // Tell tracking subscribers about the new rider: latest position and ETA once the rider is assigned.
    tracking.onRiderPing(id);
    return ResponseEntity.ok().header("X-Order-Id", orderId).build();
  }

  private static void requireRiderOwns(Authentication authentication, String id) {
    if (!"RIDER".equals(roleOf(authentication)) || !id.equals(authentication.getName())) {
      throw new WebException(ErrorCode.FORBIDDEN, "a rider can only see and accept their own offers");
    }
  }

  private static String roleOf(Authentication authentication) {
    return authentication.getAuthorities().stream()
        .map(a -> a.getAuthority().replace("ROLE_", ""))
        .findFirst().orElse(null);
  }

  private static void requireUuid(String value, String field) {
    if (value == null || value.isBlank()) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, field + " is required");
    }
    try {
      java.util.UUID.fromString(value);
    } catch (IllegalArgumentException e) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "invalid " + field);
    }
  }
}
