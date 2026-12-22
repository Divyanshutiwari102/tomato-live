package com.rideapp.health;

import java.time.Instant;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Liveness check. Always implemented: reports UP when the servlet container is
 * able to serve requests. Dependency health (PostgreSQL/Redis) is surfaced by
 * actuator indicators once features write to them; this endpoint itself does
 * not block on an external call so /health keeps answering during startup.
 */
@RestController
public class HealthController {

  @GetMapping("/health")
  public ResponseEntity<HealthResponse> health() {
    return ResponseEntity.ok(new HealthResponse("UP", Instant.now().toString()));
  }

  public record HealthResponse(String status, String timestamp) {}
}
