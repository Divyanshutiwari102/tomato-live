package com.rideapp.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Seeds a single admin user from env vars `ADMIN_EMAIL` / `ADMIN_PASSWORD` on
 * startup, idempotently. Public registration can never create an admin, so this
 * is the only way an admin account exists.
 */
@Component
public class AdminSeeder implements CommandLineRunner {

  private final NamedParameterJdbcTemplate jdbc;
  private final PasswordEncoder passwordEncoder;

  @Value("${ADMIN_EMAIL:}")
  private String adminEmail;

  @Value("${ADMIN_PASSWORD:}")
  private String adminPassword;

  public AdminSeeder(NamedParameterJdbcTemplate jdbc, PasswordEncoder passwordEncoder) {
    this.jdbc = jdbc;
    this.passwordEncoder = passwordEncoder;
  }

  @Override
  public void run(String... args) {
    if (adminEmail == null || adminEmail.isBlank()
        || adminPassword == null || adminPassword.isBlank()) {
      return; // no admin configured — fine for local/dev without an admin
    }
    Integer count = jdbc.queryForObject(
        "SELECT count(1) FROM app_users WHERE email=:email AND role='ADMIN'",
        new MapSqlParameterSource().addValue("email", adminEmail.toLowerCase()), Integer.class);
    if (count == null || count == 0) {
      jdbc.update(
          "INSERT INTO app_users (id, email, role, password_hash) VALUES (CAST(:id AS uuid), :email, 'ADMIN', :hash)",
          new MapSqlParameterSource()
              .addValue("id", java.util.UUID.randomUUID().toString())
              .addValue("email", adminEmail.toLowerCase())
              .addValue("hash", passwordEncoder.encode(adminPassword)));
    }
  }
}
