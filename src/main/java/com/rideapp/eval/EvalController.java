package com.rideapp.eval;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton evaluation controller (rider ratings after trip completion).
 */
@Tag(name = "eval")
@RestController
@RequestMapping("/api/eval")
public class EvalController {

  @PostMapping("/ratings")
  public ResponseEntity<Void> rate() {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "evaluation ratings are not implemented yet");
  }
}
