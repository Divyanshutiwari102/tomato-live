package com.rideapp.rider;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton rider controller (brief contract endpoint, not yet implemented).
 * POST /api/riders/{id}/location — rider location pings (every 5s) go to Redis
 * GEO, never PostgreSQL per ping (DESIGN §4). Rider registration is not part of
 * the brief contract and was removed here.
 */
@Tag(name = "rider")
@RestController
@RequestMapping("/api/riders")
public class RiderController {

  public record LocationRequest(double latitude, double longitude) {}

  @PostMapping("/{id}/location")
  public ResponseEntity<Void> location(@PathVariable String id,
                                       @RequestBody LocationRequest request) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "rider location write is not implemented yet");
  }
}
