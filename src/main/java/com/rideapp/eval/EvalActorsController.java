package com.rideapp.eval;

import com.rideapp.auth.AuthService;
import com.rideapp.auth.JwtService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Test hook: POST /api/eval/actors. Creates fixture riders, restaurants and
 * customers and returns a signed JWT for each actor so tests can call protected
 * endpoints. No auth. Only present when eval.hooks-enabled=true
 * (EVAL_HOOKS_ENABLED env). Emails are UUID-based so repeated calls never
 * collide.
 */
@Validated
@ConditionalOnProperty(name = "eval.hooks-enabled", havingValue = "true")
@RestController
@RequestMapping("/api/eval")
public class EvalActorsController {

  private final NamedParameterJdbcTemplate jdbc;
  private final JwtService jwtService;
  private final PasswordEncoder passwordEncoder;

  public EvalActorsController(NamedParameterJdbcTemplate jdbc, JwtService jwtService,
                              PasswordEncoder passwordEncoder) {
    this.jdbc = jdbc;
    this.jwtService = jwtService;
    this.passwordEncoder = passwordEncoder;
  }

  public record Near(Double lat, Double lng) {}

  public record ActorsRequest(@NotNull Integer riders,
                              @NotNull Integer restaurants,
                              @NotNull Integer customers,
                              @NotNull Near near,
                              @NotNull Integer rider_capacity) {}

  public record Actor(String id, String token, Integer capacity) {}
  public record PlainActor(String id, String token) {}
  public record ActorsResponse(List<Actor> riders, List<PlainActor> restaurants, List<PlainActor> customers) {}

  @PostMapping("/actors")
  public ResponseEntity<ActorsResponse> actors(@RequestBody ActorsRequest req) {
    if (req.near.lat == null || req.near.lng == null) {
      throw new com.rideapp.common.WebException(
          com.rideapp.common.ErrorCode.VALIDATION_FAILED, "near.lat and near.lng are required");
    }
    String dummyHash = passwordEncoder.encode("eval-actor");
    List<Actor> outRiders = new ArrayList<>();
    List<PlainActor> outRestaurants = new ArrayList<>();
    List<PlainActor> outCustomers = new ArrayList<>();

    for (int i = 0; i < req.riders; i++) {
      String id = UUID.randomUUID().toString();
      String email = "eval-rider-" + id + "@example.com";
      jdbc.update(
          "INSERT INTO app_users (id, email, role, password_hash) VALUES (CAST(:id AS uuid), :email, 'RIDER', :hash)",
          params(id, email, dummyHash));
      jdbc.update(
          "INSERT INTO riders (id, capacity) VALUES (CAST(:id AS uuid), :cap)",
          new MapSqlParameterSource().addValue("id", id).addValue("cap", req.rider_capacity));
      outRiders.add(new Actor(id, jwtService.generateToken(id, email, "RIDER"), req.rider_capacity));
    }
    for (int i = 0; i < req.restaurants; i++) {
      String id = UUID.randomUUID().toString();
      String email = "eval-restaurant-" + id + "@example.com";
      jdbc.update(
          "INSERT INTO app_users (id, email, role, password_hash) VALUES (CAST(:id AS uuid), :email, 'RESTAURANT', :hash)",
          params(id, email, dummyHash));
      // Store the restaurant's pickup location from "near" so dispatch can find
      // the nearest restaurant for an order (brief §Location store).
      jdbc.update(
          "INSERT INTO restaurants (id, latitude, longitude) VALUES (CAST(:id AS uuid), :lat, :lng)",
          new MapSqlParameterSource()
              .addValue("id", id)
              .addValue("lat", req.near.lat)
              .addValue("lng", req.near.lng));
      outRestaurants.add(new PlainActor(id, jwtService.generateToken(id, email, "RESTAURANT")));
    }
    for (int i = 0; i < req.customers; i++) {
      String id = UUID.randomUUID().toString();
      String email = "eval-customer-" + id + "@example.com";
      jdbc.update(
          "INSERT INTO app_users (id, email, role, password_hash) VALUES (CAST(:id AS uuid), :email, 'CUSTOMER', :hash)",
          params(id, email, dummyHash));
      outCustomers.add(new PlainActor(id, jwtService.generateToken(id, email, "CUSTOMER")));
    }
    return ResponseEntity.ok(new ActorsResponse(outRiders, outRestaurants, outCustomers));
  }

  private MapSqlParameterSource params(String id, String email, String hash) {
    return new MapSqlParameterSource()
        .addValue("id", id).addValue("email", email).addValue("hash", hash);
  }
}
