package com.rideapp.auth;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;

/**
 * M1 auth: public register/login issuing JWTs, plus /me and an admin-only
 * /admin/me to exercise role checks. All responses use the standard error
 * envelope via WebException / the global handler.
 */
@Validated
@RestController
@RequestMapping("/api/auth")
public class AuthController {

  private final AuthService authService;
  private final JwtService jwtService;
  private final NamedParameterJdbcTemplate jdbc;

  public AuthController(AuthService authService, JwtService jwtService,
                        NamedParameterJdbcTemplate jdbc) {
    this.authService = authService;
    this.jwtService = jwtService;
    this.jdbc = jdbc;
  }

  public record RegisterRequest(@Email String email,
                                @NotBlank String password,
                                @NotBlank String role) {}

  public record LoginRequest(@Email String email,
                             @NotBlank String password) {}

  public record AuthResponse(String id, String email, String role, String token) {}

  public record UserResponse(String id, String email, String role) {}

  @PostMapping("/register")
  public ResponseEntity<AuthResponse> register(@RequestBody RegisterRequest req) {
    var user = authService.register(req.email, req.password, req.role);
    String token = jwtService.generateToken(user.id(), user.email(), user.role());
    return ResponseEntity.ok(new AuthResponse(user.id(), user.email(), user.role(), token));
  }

  @PostMapping("/login")
  public ResponseEntity<AuthResponse> login(@RequestBody LoginRequest req) {
    var user = authService.login(req.email, req.password);
    String token = jwtService.generateToken(user.id(), user.email(), user.role());
    return ResponseEntity.ok(new AuthResponse(user.id(), user.email(), user.role(), token));
  }

  @GetMapping("/me")
  public ResponseEntity<UserResponse> me(Authentication authentication) {
    String userId = authentication.getName();
    var user = jdbc.queryForObject(
        "SELECT id, email, role FROM app_users WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", userId),
        (rs, rowNum) -> new UserResponse(rs.getString("id"), rs.getString("email"), rs.getString("role")));
    if (user == null) {
      throw new WebException(ErrorCode.RESOURCE_NOT_FOUND, "user not found");
    }
    return ResponseEntity.ok(user);
  }

  /** Why: an admin-only endpoint so the walkthrough can observe a real 403 for a non-admin caller. */
  @GetMapping("/admin/me")
  @PreAuthorize("hasRole('ADMIN')")
  public ResponseEntity<UserResponse> adminMe(Authentication authentication) {
    String userId = authentication.getName();
    var user = jdbc.queryForObject(
        "SELECT id, email, role FROM app_users WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", userId),
        (rs, rowNum) -> new UserResponse(rs.getString("id"), rs.getString("email"), rs.getString("role")));
    return ResponseEntity.ok(user);
  }
}
