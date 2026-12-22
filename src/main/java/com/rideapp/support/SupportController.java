package com.rideapp.support;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton support controller. Post-acceptance cancellations route through
 * support tickets (DESIGN §2 cancellation rules).
 */
@Tag(name = "support")
@RestController
@RequestMapping("/api/support")
public class SupportController {

  @PostMapping("/tickets")
  public ResponseEntity<Void> ticket() {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "support tickets are not implemented yet");
  }
}
