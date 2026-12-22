package com.rideapp.auth;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Registration and login for the four brief roles.
 * Public registration never creates an admin; an admin is seeded from env vars
 * by {@link AdminSeeder}.
 */
@Service
public class AuthService {

  public static final String DEFAULT_RIDER_CAPACITY = "2";

  private final NamedParameterJdbcTemplate jdbc;
  private final PasswordEncoder passwordEncoder;

  public AuthService(NamedParameterJdbcTemplate jdbc, PasswordEncoder passwordEncoder) {
    this.jdbc = jdbc;
    this.passwordEncoder = passwordEncoder;
  }

  /** Why: create a customer/restaurant/rider account and return the new user row. */
  @Transactional
  public AppUser register(String email, String password, String role) {
    validateRole(role);
    if ("ADMIN".equalsIgnoreCase(role)) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "public registration cannot create an admin");
    }
    if (emailExists(email)) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "email already registered");
    }
    String id = UUID.randomUUID().toString();
    String hash = passwordEncoder.encode(password);
    jdbc.update(
        "INSERT INTO app_users (id, email, role, password_hash) VALUES (CAST(:id AS uuid), :email, :role, :hash)",
        params(id, email, role, hash));
    if ("RIDER".equalsIgnoreCase(role)) {
      // cap must bind as an Integer (not the String default) for the integer capacity column.
      jdbc.update(
          "INSERT INTO riders (id, capacity) VALUES (CAST(:id AS uuid), :cap)",
          new MapSqlParameterSource().addValue("id", id).addValue("cap", Integer.valueOf(DEFAULT_RIDER_CAPACITY)));
    }
    return new AppUser(id, email.toLowerCase(), role.toUpperCase());
  }

  /** Why: verify email/password and return the user row, or throw INVALID_CREDENTIALS. */
  public AppUser login(String email, String password) {
    String sql = "SELECT id, email, role, password_hash FROM app_users WHERE email=:email AND role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN')";
    AppUser user;
    try {
      user = jdbc.queryForObject(sql, new MapSqlParameterSource().addValue("email", email.toLowerCase()),
          (rs, rowNum) -> new AppUser(
              rs.getString("id"), rs.getString("email"), rs.getString("role")));
    } catch (Exception e) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "invalid email or password");
    }
    String hash = jdbc.queryForObject(
        "SELECT password_hash FROM app_users WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", user.id), String.class);
    if (!passwordEncoder.matches(password, hash)) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "invalid email or password");
    }
    return user;
  }

  private boolean emailExists(String email) {
    Integer count = jdbc.queryForObject(
        "SELECT count(1) FROM app_users WHERE email=:email",
        new MapSqlParameterSource().addValue("email", email.toLowerCase()), Integer.class);
    return count != null && count > 0;
  }

  private void validateRole(String role) {
    if (role == null || role.isBlank()) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "role is required");
    }
    String r = role.toUpperCase();
    switch (r) {
      case "CUSTOMER", "RESTAURANT", "RIDER", "ADMIN" -> {}
      default -> throw new WebException(ErrorCode.VALIDATION_FAILED, "invalid role: " + role);
    }
  }

  private MapSqlParameterSource params(String id, String email, String role, String hash) {
    return new MapSqlParameterSource()
        .addValue("id", id)
        .addValue("email", email.toLowerCase())
        .addValue("role", role.toUpperCase())
        .addValue("hash", hash);
  }

  public record AppUser(String id, String email, String role) {}
}
