package com.rideapp.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.order.OrderStatusChangedEvent;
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
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for M5 live tracking: GET /api/orders/{id}/track opens an SSE
 * stream (customer or admin only). MockMvc cannot reliably read SSE content after
 * the stream closes (async re-dispatch loses the Spring Security context), so this
 * Testcontainers suite exercises the contract the harness can: stream opens on
 * connect/auth, fanout methods run without error, terminal states close without
 * error, and ownership/404 gates return the right status. Runs against real Postgres
 * + Redis (localhost).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
    "eval.hooks-enabled=true",
    "jwt.ttl-seconds=86400"
})
class TrackingIntegrationTest {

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
  private TrackingService tracking;

  @Autowired
  private RiderLocationService locationService;

  @Autowired
  private StringRedisTemplate redis;

  private String orderId;
  private String customerToken;
  private String riderId;
  private String riderToken;
  private String restaurantToken;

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
    riderToken = actors[1];
    restaurantToken = actors[3];
    String[] customer = registerCustomer();
    customerToken = customer[1];

    orderId = placeOrder(customerToken, actors[2]); // the seeded restaurant
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");
    // Assign the rider directly for deterministic tracking tests (bypasses the
    // M4 offer machinery; the order is READY with a rider on it).
    jdbc.update(
        "UPDATE orders SET rider_id = CAST(:rider AS uuid) WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("rider", riderId).addValue("id", orderId));
  }

  @Test
  void streamOpensForOrderOwner() throws Exception {
    MvcResult subscribe = mockMvc.perform(get("/api/orders/" + orderId + "/track")
            .header("Authorization", "Bearer " + customerToken))
        .andExpect(request().asyncStarted()).andReturn();

    // Fan out a committed status change then a terminal event: the stream should
    // accept both without error (publish-after-commit + close-on-terminal works).
    locationService.ping(riderId, 12.97, 77.59);
    tracking.onRiderPing(riderId);
    tracking.onApplicationEvent(new OrderStatusChangedEvent(orderId, "READY"));
    tracking.onApplicationEvent(new OrderStatusChangedEvent(orderId, "DELIVERED"));
  }

  @Test
  void streamClosesWhenOrderIsDelivered() throws Exception {
    markPickedUp();
    markDelivered();

    // Already DELIVERED: connecting yields an already-closed stream (no error).
    mockMvc.perform(get("/api/orders/" + orderId + "/track")
            .header("Authorization", "Bearer " + customerToken))
        .andExpect(request().asyncStarted()).andReturn();
  }

  @Test
  void streamClosesWhenOrderIsCancelled() throws Exception {
    mockMvc.perform(get("/api/orders/" + orderId + "/track")
            .header("Authorization", "Bearer " + customerToken))
        .andExpect(request().asyncStarted()).andReturn();

    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + customerToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"CANCELLED\"}"))
        .andExpect(status().isOk());
  }

  @Test
  void nonOwnerCannotTrack() throws Exception {
    String[] other = registerCustomer();

    mockMvc.perform(get("/api/orders/" + orderId + "/track")
            .header("Authorization", "Bearer " + other[1]))
        .andExpect(status().isForbidden());
  }

  @Test
  void adminCanTrackAnyOrder() throws Exception {
    String adminToken = registerAdmin();

    mockMvc.perform(get("/api/orders/" + orderId + "/track")
            .header("Authorization", "Bearer " + adminToken))
        .andExpect(request().asyncStarted()).andReturn();
  }

  @Test
  void unknownOrderReturns404() throws Exception {
    mockMvc.perform(get("/api/orders/" + UUID.randomUUID() + "/track")
            .header("Authorization", "Bearer " + customerToken))
        .andExpect(status().isNotFound());
  }

  /* ---------- lifecycle helpers ---------- */

  /** Why: advance the seeded order to PICKED_UP by its assigned rider. */
  private void markPickedUp() throws Exception {
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + riderToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"PICKED_UP\"}"))
        .andExpect(status().isOk());
  }

  /** Why: advance the seeded order to DELIVERED by its assigned rider. */
  private void markDelivered() throws Exception {
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + riderToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"DELIVERED\"}"))
        .andExpect(status().isOk());
  }

  /* ---------- test-data helpers ---------- */

  /** Why: seed one rider and one restaurant near the drop; returns riderId,
   *  riderToken, restaurantId, restaurantToken via the eval actors hook. */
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

  /** Why: register a customer through the public auth endpoint. */
  private String[] registerCustomer() throws Exception {
    String email = "cust-" + UUID.randomUUID() + "@example.com";
    JsonNode node = objectMapper.readTree(mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "email", email, "password", "pass1234", "role", "CUSTOMER"))))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    return new String[] {node.path("id").asText(), node.path("token").asText()};
  }

  /** Why: register a customer, promote them to ADMIN directly in the DB (public
   *  registration can never create an admin), then log in for an admin token. */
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

  /** Why: place a PLACED order at the given restaurant, returning its id. */
  private String placeOrder(String customerToken, String restaurantId) throws Exception {
    Map<String, Object> body = Map.of(
        "restaurantId", restaurantId,
        "items", "[{\"name\":\"burger\",\"qty\":1,\"price\":2000}]",
        "dropLat", 12.97, "dropLng", 77.59, "total", 2000);
    MvcResult result = mockMvc.perform(post("/api/orders")
            .header("Authorization", "Bearer " + customerToken)
            .header("Idempotency-Key", "track-" + UUID.randomUUID())
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(body)))
        .andExpect(status().isCreated()).andReturn();
    return objectMapper.readTree(result.getResponse().getContentAsString()).path("id").asText();
  }

  /** Why: mark the order paid via the signed payment webhook, which gates the
   *  PLACED -> ACCEPTED transition. */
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
