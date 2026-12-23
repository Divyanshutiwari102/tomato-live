package com.rideapp.order;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.payment.PaymentWebhookTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for M2: idempotent order creation per (customer, key), the
 * PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED state machine with
 * cancellation, role/ownership gating, conditional UPDATE guards, and the
 * payment-gated ACCEPTED transition. Runs against a real PostgreSQL
 * (localhost:5432 by default, as in docker compose). Redis is optional — the
 * READY stream publish is guarded by try/catch.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
class OrderServiceIntegrationTest {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15");

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("jwt.ttl-seconds", () -> "86400");
  }

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private NamedParameterJdbcTemplate jdbc;

  private String customerToken;
  private String customerId;
  private String restaurantToken;
  private String restaurantId;

  @BeforeEach
  void registerCustomerAndRestaurant() throws Exception {
    Actor customer = register("cust-" + uuid(), "pass1234", "CUSTOMER");
    customerId = customer.id();
    customerToken = customer.token();
    Actor restaurant = register("rest-" + uuid(), "pass1234", "RESTAURANT");
    restaurantId = restaurant.id();
    restaurantToken = restaurant.token();
  }

  /* ---------- create / get ---------- */

  @Test
  void createOrderReturnsPlacedAndIsReadableByParticipants() throws Exception {
    Actor rider = register("rider-" + uuid(), "pass1234", "RIDER");
    String riderToken = rider.token();

    String key = "key-" + uuid();
    Map<String, Object> body = orderBody(1250);

    MvcResult created = createOrder(customerToken, key, body);
    assertThat(created.getResponse().getStatus()).isEqualTo(201);
    assertThat(json(created).path("status").asText()).isEqualTo("PLACED");
    assertThat(json(created).path("total").asInt()).isEqualTo(1250);
    String orderId = json(created).path("id").asText();

    mockMvc.perform(get("/api/orders/" + orderId)
            .header("Authorization", "Bearer " + customerToken))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(orderId))
        .andExpect(jsonPath("$.status").value("PLACED"));

    mockMvc.perform(get("/api/orders/" + orderId)
            .header("Authorization", "Bearer " + restaurantToken))
        .andExpect(status().isOk());

    // A rider with no assignment to this order cannot view it.
    mockMvc.perform(get("/api/orders/" + orderId)
            .header("Authorization", "Bearer " + riderToken))
        .andExpect(status().isForbidden());
  }

  /* ---------- state machine transitions ---------- */

  @Test
  void illegalTransitionsAreRejected() throws Exception {
    String orderId = placeOrder();

    // PLACED cannot jump straight to READY or DELIVERED, and unknown statuses are rejected.
    transitionExpectConflict(customerToken, orderId, "READY");
    transitionExpectConflict(customerToken, orderId, "DELIVERED");
    transitionExpectConflict(customerToken, orderId, "SHIPPED");
    // A customer cannot accept (wrong role) and a restaurant cannot cancel
    // (wrong role / non-owner): valid transitions attempted by the wrong caller
    // are 403, while illegal state changes stay 409.
    transitionExpectForbidden(customerToken, orderId, "ACCEPTED");
    transitionExpectForbidden(restaurantToken, orderId, "CANCELLED");

    // The customer may cancel while PLACED.
    transitionOk(customerToken, orderId, "CANCELLED", "CANCELLED");

    // CANCELLED is terminal.
    transitionExpectConflict(customerToken, orderId, "ACCEPTED");
    transitionExpectConflict(customerToken, orderId, "CANCELLED");
  }

  @Test
  void acceptRequiresPaymentAndProceedsThroughStateMachine() throws Exception {
    Actor rider = register("rider-" + uuid(), "pass1234", "RIDER");
    String riderToken = rider.token();

    String orderId = placeOrder();

    // Before payment, the restaurant cannot accept.
    transitionExpectConflict(restaurantToken, orderId, "ACCEPTED");

    // Payment webhook marks the order paid.
    succeededWebhook(orderId, 2000);

    // Now the restaurant can accept, then mark it ready.
    transitionOk(restaurantToken, orderId, "ACCEPTED", "ACCEPTED");
    // Already ACCEPTED: accepting again is rejected.
    transitionExpectConflict(restaurantToken, orderId, "ACCEPTED");
    transitionOk(restaurantToken, orderId, "READY", "READY");

    // Assign the rider directly (dispatch / M4 is not built yet).
    jdbc.update("UPDATE orders SET rider_id = CAST(:rider AS uuid) WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("rider", rider.id()).addValue("id", orderId));

    // Only the assigned rider may pick up: customer is the wrong role -> 403.
    transitionExpectForbidden(customerToken, orderId, "PICKED_UP");
    transitionOk(riderToken, orderId, "PICKED_UP", "PICKED_UP");
    transitionExpectConflict(customerToken, orderId, "PICKED_UP");
    transitionExpectConflict(riderToken, orderId, "PICKED_UP"); // already PICKED_UP
    transitionOk(riderToken, orderId, "DELIVERED", "DELIVERED");
    transitionExpectConflict(riderToken, orderId, "DELIVERED"); // terminal

    // DELIVERED is terminal: cancellation now goes through support.
    transitionExpectConflict(customerToken, orderId, "CANCELLED");

    String status = jdbc.queryForObject(
        "SELECT status FROM orders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), String.class);
    assertThat(status).isEqualTo("DELIVERED");
  }

  /* ---------- idempotency ---------- */

  @Test
  void parallelIdempotentCreatesReturnTheSameOrder() throws Exception {
    Actor restaurant2 = register("rest2-" + uuid(), "pass1234", "RESTAURANT");
    String key = "idem-" + uuid();
    Map<String, Object> body = orderBody(500);

    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      CompletableFuture<MvcResult>[] futures = new CompletableFuture[] {
        CompletableFuture.supplyAsync(() -> performCreate(customerToken, key, body), pool),
        CompletableFuture.supplyAsync(() -> performCreate(customerToken, key, body), pool),
        CompletableFuture.supplyAsync(() -> performCreate(customerToken, key, body), pool),
        CompletableFuture.supplyAsync(() -> performCreate(customerToken, key, body), pool)
      };
      String firstId = null;
      for (CompletableFuture<MvcResult> f : futures) {
        MvcResult result = f.join();
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        String id = json(result).path("id").asText();
        if (firstId == null) {
          firstId = id;
        }
        assertThat(id).isEqualTo(firstId);
      }
    } finally {
      pool.shutdownNow();
    }

    // Exactly one order row for this customer + key.
    Integer count = jdbc.queryForObject(
        "SELECT count(1) FROM orders WHERE customer_id = CAST(:cid AS uuid) AND idempotency_key = :key",
        new MapSqlParameterSource().addValue("cid", customerId).addValue("key", key), Integer.class);
    assertThat(count).isEqualTo(1);

    // Same key, different body -> 409.
    Map<String, Object> otherBody = orderBody(999);
    otherBody.put("restaurantId", restaurant2.id());
    MvcResult conflict = performCreate(customerToken, key, otherBody);
    assertThat(conflict.getResponse().getStatus()).isEqualTo(409);
    assertThat(json(conflict).path("error").path("code").asText()).isEqualTo("IDEMPOTENCY_CONFLICT");

    // Keys are scoped per customer: another customer with the same key gets a new order.
    Actor otherCustomer = register("cust2-" + uuid(), "pass1234", "CUSTOMER");
    MvcResult otherOrder = performCreate(otherCustomer.token(), key, orderBody(500));
    assertThat(otherOrder.getResponse().getStatus()).isEqualTo(201);
    assertThat(json(otherOrder).path("id").asText()).isNotEqualTo(firstIdOf(customerToken, key, body));
  }

  /* ---------- helpers ---------- */

  private Map<String, Object> orderBody(Integer total) {
    // HashMap so callers can swap fields (e.g. same idempotency key, different body).
    return new HashMap<>(Map.of(
        "restaurantId", restaurantId,
        "items", "[{\"name\":\"item\",\"qty\":1}]",
        "total", total,
        "dropLat", 12.97, "dropLng", 77.59));
  }

  private MvcResult performCreate(String token, String key, Map<String, Object> body) {
    try {
      MvcResult result = mockMvc.perform(post("/api/orders")
              .header("Authorization", "Bearer " + token)
              .header("Idempotency-Key", key)
              .contentType(MediaType.APPLICATION_JSON)
              .content(objectMapper.writeValueAsString(body)))
          .andReturn();
      return result;
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private String placeOrder() throws Exception {
    MvcResult result = createOrder(customerToken, "key-" + uuid(), orderBody(2000));
    assertThat(result.getResponse().getStatus()).isEqualTo(201);
    return json(result).path("id").asText();
  }

  private String firstIdOf(String token, String key, Map<String, Object> body) throws Exception {
    MvcResult result = performCreate(token, key, body);
    assertThat(result.getResponse().getStatus()).isEqualTo(201);
    return json(result).path("id").asText();
  }

  private MvcResult createOrder(String token, String key, Map<String, Object> body) throws Exception {
    return performCreate(token, key, body);
  }

  private void transitionExpectConflict(String token, String orderId, String toStatus) throws Exception {
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"" + toStatus + "\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").isNotEmpty());
  }

  private void transitionExpectForbidden(String token, String orderId, String toStatus) throws Exception {
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"" + toStatus + "\"}"))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").isNotEmpty());
  }

  private void transitionOk(String token, String orderId, String toStatus, String expectedStatus) throws Exception {
    MvcResult result = mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"" + toStatus + "\"}"))
        .andExpect(status().isOk())
        .andReturn();
    assertThat(json(result).path("status").asText()).isEqualTo(expectedStatus);
  }

  private void succeededWebhook(String orderId, Integer amount) throws Exception {
    String body = objectMapper.writeValueAsString(Map.of(
        "id", "wh-evt-" + uuid(),
        "type", "payment.succeeded",
        "data", Map.of("order_id", orderId, "amount", amount)));
    long now = System.currentTimeMillis() / 1000;
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, now))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk());
  }

  private Actor register(String email, String password, String role) throws Exception {
    JsonNode node = json(mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new RegisterRequest(email, password, role))))
        .andExpect(status().isOk())
        .andReturn());
    return new Actor(node.path("id").asText(), node.path("token").asText());
  }

  private JsonNode json(MvcResult result) throws Exception {
    return objectMapper.readTree(result.getResponse().getContentAsString());
  }

  private static String uuid() {
    return UUID.randomUUID().toString();
  }

  record Actor(String id, String token) {}

  record RegisterRequest(String email, String password, String role) {}
}
