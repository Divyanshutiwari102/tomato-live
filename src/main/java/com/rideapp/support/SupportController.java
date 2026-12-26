package com.rideapp.support;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.fasterxml.jackson.annotation.JsonAlias;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import jakarta.validation.constraints.NotBlank;

import java.util.List;

/**
 * M7: POST /api/support/ask — AI support grounded in real order data through
 * LLM tool calls (template fallback when no LLM key is configured). Open to any
 * authenticated caller; callers can only ask about orders they participate in,
 * admins about any order. GET /api/support/delays lists active orders with a
 * delay reason (admin only).
 */
@Tag(name = "support")
@Validated
@RestController
@RequestMapping("/api/support")
public class SupportController {

  private final SupportService support;

  public SupportController(SupportService support) {
    this.support = support;
  }

  public record AskRequest(@NotBlank String question,
                           @JsonAlias("order_id") String orderId) {}

  public record AskResponse(String answer) {}

  /** Why: admin view of all active orders carrying a delay reason, computed from real data. */
  @GetMapping("/delays")
  public ResponseEntity<DelaysResponse> delays(Authentication authentication) {
    String role = roleOf(authentication);
    if (!"ADMIN".equals(role)) {
      throw new WebException(ErrorCode.FORBIDDEN, "only admins can list delayed orders");
    }
    return ResponseEntity.ok(new DelaysResponse(support.delays().stream()
        .map(d -> new Delay(d.order_id(), d.status(), d.rider_id(), d.delay_reason(),
            d.eta_seconds(), d.rider_lat(), d.rider_lng())).toList()));
  }

  public record Delay(String order_id, String status, String rider_id, String delay_reason,
                      Double eta_seconds, Double rider_lat, Double rider_lng) {}

  public record DelaysResponse(List<Delay> delays) {}

  /** Why: answer a support question about an order, enforcing ownership and grounding the answer in real data. */
  @PostMapping("/ask")
  public ResponseEntity<AskResponse> ask(Authentication authentication,
                                         @RequestBody AskRequest req) {
    String userId = authentication.getName();
    String role = roleOf(authentication);
    if (req.question() == null || req.question().isBlank()) {
      throw new WebException(ErrorCode.MISSING_PARAMETER, "question is required");
    }
    return ResponseEntity.ok(new AskResponse(support.ask(userId, role, req.question(), req.orderId())));
  }

  /** Why: role of the caller (ROLE_<role> authorities come from the JWT). */
  private static String roleOf(Authentication authentication) {
    return authentication.getAuthorities().stream()
        .map(GrantedAuthority::getAuthority)
        .findFirst()
        .map(a -> a.startsWith("ROLE_") ? a.substring(5) : a)
        .orElseThrow(() -> new WebException(ErrorCode.FORBIDDEN, "caller has no role"));
  }
}
