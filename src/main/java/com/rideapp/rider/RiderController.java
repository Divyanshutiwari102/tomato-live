package com.rideapp.rider;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M3: rider location write. POST /api/riders/{id}/location with {latitude,
 * longitude}; stored in Redis GEO + last-seen set only — no Postgres write per
 * ping. A rider can only update their own location.
 */
@Tag(name = "rider")
@Validated
@RestController
@RequestMapping("/api/riders")
public class RiderController {

  public record LocationRequest(@NotNull Double latitude, @NotNull Double longitude) {}

  private final RiderLocationService locationService;

  public RiderController(RiderLocationService locationService) {
    this.locationService = locationService;
  }

  @PostMapping("/{id}/location")
  public ResponseEntity<Void> location(@PathVariable String id, Authentication authentication,
                                       @RequestBody @Valid LocationRequest request) {
    String userId = authentication.getName();
    if (!"RIDER".equals(roleOf(authentication)) || !id.equals(userId)) {
      throw new WebException(ErrorCode.FORBIDDEN, "a rider can only update their own location");
    }
    requireUuid(id, "rider_id");
    locationService.ping(id, request.latitude(), request.longitude());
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
