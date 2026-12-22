package com.rideapp.auth;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton auth controller. Real registration/login (password hashing, JWT
 * issuance via auth.JwtService) is the auth feature; until then every endpoint
 * answers 501 with the standard envelope so /docs stays truthful.
 */
@Tag(name = "auth")
@RestController
@RequestMapping("/api/auth")
public class AuthController {

  public record RegisterRequest(String email, String password, String role) {}

  public record LoginRequest(String email, String password) {}

  @PostMapping("/register")
  public ResponseEntity<Void> register(@RequestBody RegisterRequest request) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "registration is not implemented yet");
  }

  @PostMapping("/login")
  public ResponseEntity<Void> login(@RequestBody LoginRequest request) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "login is not implemented yet");
  }
}
