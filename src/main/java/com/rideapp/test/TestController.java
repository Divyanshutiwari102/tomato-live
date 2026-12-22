package com.rideapp.test;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only hooks for the automated black-box suite (test profile only).
 *
 * POST /api/test/reset   -> TRUNCATE app_users, riders, orders
 * POST /api/test/seed    -> fixture riders (capacity 3) + CREATED orders
 * These run against a real PostgreSQL (docker-compose or Testcontainers) and
 * never against production data.
 */
@Profile("test")
@RestController
@RequestMapping("/api/test")
public class TestController {

  private final NamedParameterJdbcTemplate jdbc;

  public TestController(NamedParameterJdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  @PostMapping("/reset")
  @Transactional
  public void reset() {
    jdbc.update("TRUNCATE app_users, riders, orders RESTART IDENTITY CASCADE",
        new MapSqlParameterSource());
  }

  @PostMapping("/seed")
  @Transactional
  public void seed() {
    jdbc.update("INSERT INTO app_users (email, role, password_hash) VALUES ('rider1@example.com', 'RIDER', 'x')",
        new MapSqlParameterSource());
    // The seed data grows with the test suite; keep it minimal in the skeleton.
  }
}
