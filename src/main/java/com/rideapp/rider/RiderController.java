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
 * Skeleton rider controller. The location write is the only rider feature that
 * already has a target store: Redis GEOADD rider:locations plus an XADD to the
 * rider's location stream. Never PostgreSQL per ping (DESIGN §4).
 */
@Tag(name = "rider")
@RestController
@RequestMapping("/api/riders")
public class RiderController {

  public record LocationRequest(double latitude, double longitude) {}

  @PostMapping
  public ResponseEntity<Void> register() {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "rider registration is not implemented yet");
  }

  @PostMapping("/{id}/location")
  public ResponseEntity<Void> location(@PathVariable String id,
                                       @RequestBody LocationRequest request) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "rider location write is not implemented yet");
  }
}
