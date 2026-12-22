package com.rideapp.payment;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton payment controller (DESIGN assumption A10: no provider integrated).
 */
@Tag(name = "payment")
@RestController
@RequestMapping("/api/payments")
public class PaymentController {

  @PostMapping("/{orderId}")
  public ResponseEntity<Void> pay(@PathVariable String orderId) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "payment is not implemented yet");
  }
}
