package com.rideapp.rider;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.tracking.TrackingService;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M3: rider location write. POST /api/riders/{id}/location accepts {lat, lng}
 * (preferred) or {latitude, longitude}; stored in Redis GEO + last-seen set
 * only — no Postgres write per ping. Values outside [-90, 90] / [-180, 180]
 * are rejected with 400. A rider can only update their own location.
 */
@Tag(name = "rider")
@RestController
@RequestMapping("/api/riders")
public class RiderController {

  public record LocationRequest(Double lat, Double lng, Double latitude, Double longitude) {}

  private final RiderLocationService locationService;
  private final TrackingService tracking;

  public RiderController(RiderLocationService locationService, TrackingService tracking) {
    this.locationService = locationService;
    this.tracking = tracking;
  }

  @PostMapping("/{id}/location")
  public ResponseEntity<Void> location(@PathVariable String id, Authentication authentication,
                                       @RequestBody LocationRequest request) {
    String userId = authentication.getName();
    if (!"RIDER".equals(roleOf(authentication)) || !id.equals(userId)) {
      throw new WebException(ErrorCode.FORBIDDEN, "a rider can only update their own location");
    }
    requireUuid(id, "rider_id");

    Double lat = request.lat() != null ? request.lat() : request.latitude();
    Double lng = request.lng() != null ? request.lng() : request.longitude();
    if (lat == null || lng == null) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "lat and lng are required");
    }
    if (lat < -90 || lat > 90) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "lat must be between -90 and 90");
    }
    if (lng < -180 || lng > 180) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "lng must be between -180 and 180");
    }
    locationService.ping(id, lat, lng);
    // Fan out the new position to tracking subscribers of the rider's orders.
    tracking.onRiderPing(id);
    return ResponseEntity.ok().build();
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
