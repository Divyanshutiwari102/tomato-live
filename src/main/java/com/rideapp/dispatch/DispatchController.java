package com.rideapp.dispatch;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton dispatch controller. /api/dispatch/trigger only records intent —
 * dispatch itself runs in DispatchScheduler (@Scheduled) and the Redis
 * Streams consumer, never inside an HTTP request (CLAUDE.md invariant 4).
 */
@Tag(name = "dispatch")
@RestController
@RequestMapping("/api/dispatch")
public class DispatchController {

  @PostMapping("/trigger")
  public ResponseEntity<Void> trigger() {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED,
        "dispatch trigger is not implemented yet; dispatch runs off-request");
  }
}
