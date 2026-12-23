package com.rideapp.payment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for M6: signed payment webhook — valid, forged, stale,
 * replayed, amount-mismatch and unknown-order cases. Runs against a real
 * PostgreSQL (localhost:5432 by default, as in docker compose).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
class PaymentWebhookIntegrationTest {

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

  private String restaurantToken;
  private String orderId;
  private Integer total = 2000;

  @BeforeEach
  void placeAnOrder() throws Exception {
    String customerToken = register("cust-" + uuid(), "pass1234", "CUSTOMER").token();
    Actor restaurant = register("rest-" + uuid(), "pass1234", "RESTAURANT");
    restaurantToken = restaurant.token();

    String key = "wh-key-" + uuid();
    MvcResult created = mockMvc.perform(post("/api/orders")
            .header("Authorization", "Bearer " + customerToken)
            .header("Idempotency-Key", key)
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(Map.of(
                "restaurantId", restaurant.id(),
                "items", "[{\"name\":\"idli\",\"qty\":1}]",
                "total", total,
                "dropLat", 12.97, "dropLng", 77.59))))
        .andExpect(status().isCreated())
        .andReturn();
    orderId = json(created).path("id").asText();
  }

  @Test
  void validWebhookMarksOrderPaidAndReplayIsIgnored() throws Exception {
    String eventId = "evt-valid-" + uuid();
    long now = System.currentTimeMillis() / 1000;
    String body = webhookBody(eventId, total);

    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, now))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk());

    // Redelivery of the same event is a replay: accepted, nothing changes.
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, now))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk());

    assertThat(paid(orderId)).isTrue();
    assertThat(eventCount(eventId)).isEqualTo(1);
  }

  @Test
  void forgedSignatureIsRejected() throws Exception {
    long now = System.currentTimeMillis() / 1000;
    String body = webhookBody("evt-forged-" + uuid(), total);
    String good = PaymentWebhookTestHelper.header(body, now);
    String forged = good.substring(0, good.length() - 5) + "00000"; // tamper v1
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", forged)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
  }

  @Test
  void missingSignatureIsRejected() throws Exception {
    String body = webhookBody("evt-nosig-" + uuid(), total);
    mockMvc.perform(post("/api/payments/webhook")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void staleTimestampIsRejected() throws Exception {
    String body = webhookBody("evt-stale-" + uuid(), total);
    long stale = (System.currentTimeMillis() / 1000) - 600; // older than the 5 minute window
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, stale))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
  }

  @Test
  void amountMismatchIsRejected() throws Exception {
    String body = webhookBody("evt-amount-" + uuid(), total + 100); // amount != order total
    long now = System.currentTimeMillis() / 1000;
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, now))
            .contentType(MediaType.APPLICATION_JSON_VALUE)
            .content(body))
        .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
  }

  @Test
  void unknownOrderIsRejected() throws Exception {
    long now = System.currentTimeMillis() / 1000;
    String body = objectMapper.writeValueAsString(Map.of(
        "id", "evt-unknown-" + uuid(),
        "type", "payment.succeeded",
        "data", Map.of("order_id", uuid(), "amount", total)));
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, now))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
  }

  @Test
  void paymentUnblocksRestaurantAccept() throws Exception {
    // Before payment the restaurant cannot accept the PLACED order.
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + restaurantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"ACCEPTED\"}"))
        .andExpect(status().isConflict());

    // A valid webhook marks the order paid; acceptance then succeeds.
    String eventId = "evt-unblock-" + uuid();
    long now = System.currentTimeMillis() / 1000;
    String body = webhookBody(eventId, total);
    mockMvc.perform(post("/api/payments/webhook")
            .header("X-Signature", PaymentWebhookTestHelper.header(body, now))
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk());

    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + restaurantToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"ACCEPTED\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACCEPTED"));
  }

  /* ---------- helpers ---------- */

  private String webhookBody(String eventId, Integer amount) throws Exception {
    return objectMapper.writeValueAsString(Map.of(
        "id", eventId,
        "type", "payment.succeeded",
        "data", Map.of("order_id", orderId, "amount", amount)));
  }

  private Boolean paid(String orderId) {
    return jdbc.queryForObject(
        "SELECT paid FROM orders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), Boolean.class);
  }

  private Integer eventCount(String eventId) {
    return jdbc.queryForObject(
        "SELECT count(1) FROM payment_events WHERE event_id = :id",
        new MapSqlParameterSource().addValue("id", eventId), Integer.class);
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
