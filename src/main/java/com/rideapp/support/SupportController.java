package com.rideapp.support;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import jakarta.validation.constraints.NotBlank;

/**
 * M7: POST /api/support/ask — AI support grounded in real order data through
 * LLM tool calls (template fallback when no LLM key is configured). Open to any
 * authenticated caller; callers can only ask about orders they participate in,
 * admins about any order.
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

  public record AskRequest(@NotBlank String question, String orderId) {}

  public record AskResponse(String answer) {}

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
