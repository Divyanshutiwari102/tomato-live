package com.rideapp.tracking;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton tracking controller. Intended read path: latest rider position from
 * Redis GEO rider:locations (fall back to the Postgres snapshot table), never a
 * blocking write. Poll-based GET per DESIGN assumption A7.
 */
@Tag(name = "tracking")
@RestController
@RequestMapping("/api/tracking")
public class TrackingController {

  @GetMapping("/orders/{orderId}")
  public ResponseEntity<Void> location(@PathVariable String orderId) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "order tracking is not implemented yet");
  }
}
