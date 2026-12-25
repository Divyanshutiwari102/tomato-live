package com.rideapp.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.payment.PaymentWebhookTestHelper;
import com.rideapp.rider.RiderLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for M7: POST /api/support/ask. Runs against real Postgres +
 * Redis (localhost); no LLM key is set so answers come from the deterministic
 * template built on real order data — proving the support answer is grounded
 * and never invents a status. Verifies auth, ownership, and the admin
 * delay-reason line.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
    "eval.hooks-enabled=true",
    "jwt.ttl-seconds=86400"
})
class SupportIntegrationTest {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15");

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
  }

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private NamedParameterJdbcTemplate jdbc;

  @Autowired
  private StringRedisTemplate redis;

  @Autowired
  private RiderLocationService locationService;

  private String orderId;
  private String customerToken;
  private String riderId;

  @BeforeEach
  void resetAndSeed() throws Exception {
    // Tests share one Redis; reset it so pings don't leak between tests.
    redis.execute((RedisCallback<Void>) connection -> {
      connection.serverCommands().flushAll();
      return null;
    });

    // Rider + restaurant online near the drop, plus one customer.
    String[] actors = seedRidersAndRestaurants();
    riderId = actors[0];
    String riderToken = actors[1];
    String restaurantToken = actors[3];
    String[] customer = registerCustomer();
    customerToken = customer[1];

    orderId = placeOrder(customerToken, actors[2]); // the seeded restaurant
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");
    // Assign the rider directly for deterministic support tests (rider NOT pinged -> offline).
    jdbc.update(
        "UPDATE orders SET rider_id = CAST(:rider AS uuid) WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("rider", riderId).addValue("id", orderId));
  }

  @Test
  void customerCanAskAboutOwnOrder() throws Exception {
    String body = mockMvc.perform(post("/api/support/ask")
            .header("Authorization", "Bearer " + customerToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "question", "where is my order?", "orderId", orderId))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    JsonNode answer = objectMapper.readTree(body).path("answer");

    // Grounded in real data: the seeded order's id and status, offline rider
    // (never pinged, so no position line is emitted).
    assertContains(answer.asText(), "Order " + orderId + " is ready.");
    assertContains(answer.asText(), "Rider " + riderId + " but appears offline");
  }

  @Test
  void adminSeesDelayReasonAndRealLocation() throws Exception {
    // Ping the rider (real position from Redis), then age the order so it looks stalled.
    locationService.ping(riderId, 12.97, 77.59);
    jdbc.update("UPDATE orders SET updated_at = now() - interval '35 minutes' " +
        "WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId));

    String adminToken = registerAdmin();
    String body = mockMvc.perform(post("/api/support/ask")
            .header("Authorization", "Bearer " + adminToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "question", "why is it late?", "orderId", orderId))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    String answer = objectMapper.readTree(body).path("answer").asText();

    assertContains(answer, "Order " + orderId + " is ready.");
    assertContains(answer, "Rider " + riderId + " is at");
    assertContains(answer, "Delay reason for ops: stalled_before_pickup");
  }

  @Test
  void nonOwnerCannotAsk() throws Exception {
    String[] other = registerCustomer();

    mockMvc.perform(post("/api/support/ask")
            .header("Authorization", "Bearer " + other[1])
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "question", "where is my order?", "orderId", orderId))))
        .andExpect(status().isForbidden());
  }

  @Test
  void unknownOrderReturns404() throws Exception {
    mockMvc.perform(post("/api/support/ask")
            .header("Authorization", "Bearer " + customerToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "question", "where is my order?", "orderId", UUID.randomUUID()))))
        .andExpect(status().isNotFound());
  }

  @Test
  void missingQuestionReturns400() throws Exception {
    mockMvc.perform(post("/api/support/ask")
            .header("Authorization", "Bearer " + customerToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of("orderId", orderId))))
        .andExpect(status().isBadRequest());
  }

  private static void assertContains(String haystack, String needle) {
    if (!haystack.contains(needle)) {
      throw new AssertionError("expected answer to contain [" + needle + "] but was: " + haystack);
    }
  }

  /* ---------- lifecycle helpers (mirror TrackingIntegrationTest) ---------- */

  private String[] seedRidersAndRestaurants() throws Exception {
    String body = objectMapper.writeValueAsString(Map.of(
        "riders", 1, "restaurants", 1, "customers", 0,
        "near", Map.of("lat", 12.97, "lng", 77.59),
        "rider_capacity", 2));
    JsonNode node = objectMapper.readTree(mockMvc.perform(post("/api/eval/actors")
            .contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    return new String[] {
        node.path("riders").path(0).path("id").asText(),
        node.path("riders").path(0).path("token").asText(),
        node.path("restaurants").path(0).path("id").asText(),
        node.path("restaurants").path(0).path("token").asText()
    };
  }

  private String[] registerCustomer() throws Exception {
    String email = "cust-" + UUID.randomUUID() + "@example.com";
    JsonNode node = objectMapper.readTree(mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "email", email, "password", "pass1234", "role", "CUSTOMER"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    return new String[] {node.path("id").asText(), node.path("token").asText()};
  }

  private String registerAdmin() throws Exception {
    String email = "admin-" + UUID.randomUUID() + "@example.com";
    JsonNode node = objectMapper.readTree(mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "email", email, "password", "pass1234", "role", "CUSTOMER"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    String id = node.path("id").asText();
    jdbc.update("UPDATE app_users SET role='ADMIN' WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", id));

    JsonNode token = objectMapper.readTree(mockMvc.perform(post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of("email", email, "password", "pass1234"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    return token.path("token").asText();
  }

  private String placeOrder(String customerToken, String restaurantId) throws Exception {
    Map<String, Object> body = Map.of(
        "restaurantId", restaurantId,
        "items", "[{\"name\":\"burger\",\"qty\":1,\"price\":2000}]",
        "dropLat", 12.97, "dropLng", 77.59, "total", 2000);
    return objectMapper.readTree(mockMvc.perform(post("/api/orders")
            .header("Authorization", "Bearer " + customerToken)
            .header("Idempotency-Key", "support-" + UUID.randomUUID())
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(body)))
        .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString())
        .path("id").asText();
  }

  private void succeededWebhook(String orderId, int amount) throws Exception {
    String body = objectMapper.writeValueAsString(Map.of(
        "id", "wh-" + UUID.randomUUID(),
        "type", "payment.succeeded",
        "data", Map.of("order_id", orderId, "amount", amount)));
    long now = Instant.now().getEpochSecond();
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, now))
            .contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk());
  }

  private void acceptStatus(String token, String orderId, String toStatus) throws Exception {
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"" + toStatus + "\"}"))
        .andExpect(status().isOk());
  }
}
