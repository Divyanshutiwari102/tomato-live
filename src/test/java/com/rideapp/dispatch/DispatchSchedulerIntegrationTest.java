package com.rideapp.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.payment.PaymentWebhookTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration test for the dispatch scheduler with the real scheduling enabled
 * ({@code dispatch.enabled=true}). Verifies queue reliability: after Redis data
 * loss (flush), a READY order still gets dispatched through the real scheduler
 * without any periodic Postgres polling.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
    "eval.hooks-enabled=true",
    "offer.ttl-seconds=30",
    "dispatch.enabled=true",
    "dispatch.drain-interval-milliseconds=200"
})
class DispatchSchedulerIntegrationTest {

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

  @Autowired
  private StringRedisTemplate redis;

  @BeforeEach
  void resetRedis() {
    redis.execute((org.springframework.data.redis.core.RedisCallback<Void>) conn -> {
      conn.serverCommands().flushAll();
      return null;
    });
  }

  @Test
  void readyOrderStillDispatchedAfterRedisFlush() throws Exception {
    // Seed one rider and one restaurant.
    String[] actors = seedActors(1, 1, 2);
    String riderId = actors[0], riderToken = actors[1];
    // 1 rider (2 entries) + 1 restaurant (2 entries) = 4 entries total.
    String restaurantId = actors[2], restaurantToken = actors[3];
    String customerToken = registerCustomer()[1];

    // Rider online near the restaurant.
    ping(riderToken, riderId);

    // Bring an order to READY (publishes to the dispatch stream after commit).
    String orderId = placeOrder(customerToken, restaurantId, 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");

    // Simulate Redis data loss: the stream, the consumer group, and the rider
    // location all disappear.
    redis.execute((org.springframework.data.redis.core.RedisCallback<Void>) conn -> {
      conn.serverCommands().flushAll();
      return null;
    });
    // The rider must re-ping so they are online again for the next offer.
    ping(riderToken, riderId);

    // The scheduler (off the request threads) detects the missing group
    // (NOGROUP), recreates it, re-queues READY orders, and offers the order.
    // No periodic Postgres polling happens while idle; this runs only because
    // Redis signaled data loss via NOGROUP.
    String offerId = waitForOffer(orderId, 10000);
    assertThat(offerId).isNotNull();

    // The offer is real and visible to the rider.
    MvcResult offers = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
            .header("Authorization", "Bearer " + riderToken))
        .andExpect(status().isOk()).andReturn();
    JsonNode node = objectMapper.readTree(offers.getResponse().getContentAsString());
    boolean found = false;
    for (JsonNode o : node.path("offers")) {
      if (offerId.equals(o.path("offer_id").asText())
          && orderId.equals(o.path("order_id").asText())) {
        found = true;
        break;
      }
    }
    assertThat(found).isTrue();
  }

  private String waitForOffer(String orderId, long timeoutMs) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      Thread.sleep(200);
      try {
        java.util.List<DispatchService.OfferRow> pending = jdbc.query(
            "SELECT offer_id, order_id, rider_id, status FROM offers WHERE order_id = CAST(:id AS uuid) AND status = 'PENDING'",
            new MapSqlParameterSource().addValue("id", orderId),
            (rs, rowNum) -> new DispatchService.OfferRow(
                rs.getString("offer_id"), rs.getString("order_id"),
                rs.getString("rider_id"), rs.getString("status")));
        if (!pending.isEmpty()) {
          return pending.get(0).offerId();
        }
      } catch (Exception ignored) {
        // keep waiting
      }
    }
    return null;
  }

  /* ---------- helpers ---------- */

  private String[] seedActors(int riders, int restaurants, int capacity) throws Exception {
    String body = objectMapper.writeValueAsString(Map.of(
        "riders", riders, "restaurants", restaurants, "customers", 0,
        "near", Map.of("lat", 12.97, "lng", 77.59),
        "rider_capacity", capacity));
    JsonNode node = objectMapper.readTree(mockMvc.perform(post("/api/eval/actors")
            .contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    List<String> out = new java.util.ArrayList<>();
    for (var r : node.path("riders")) {
      out.add(r.path("id").asText());
      out.add(r.path("token").asText());
    }
    for (var r : node.path("restaurants")) {
      out.add(r.path("id").asText());
      out.add(r.path("token").asText());
    }
    return out.toArray(new String[0]);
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

  private void ping(String token, String riderId) throws Exception {
    mockMvc.perform(post("/api/riders/" + riderId + "/location")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"latitude\":12.97,\"longitude\":77.59}"))
        .andExpect(status().isOk());
  }

  private String placeOrder(String customerToken, String restaurantId, int total) throws Exception {
    Map<String, Object> body = Map.of(
        "restaurantId", restaurantId,
        "items", "[{\"name\":\"item\",\"qty\":1,\"price\":" + total + "}]",
        "dropLat", 12.97, "dropLng", 77.59, "total", total);
    MvcResult result = mockMvc.perform(post("/api/orders")
            .header("Authorization", "Bearer " + customerToken)
            .header("Idempotency-Key", "key-" + UUID.randomUUID())
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(body)))
        .andExpect(status().isCreated()).andReturn();
    return objectMapper.readTree(result.getResponse().getContentAsString()).path("id").asText();
  }

  private void acceptStatus(String token, String orderId, String toStatus) throws Exception {
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + token)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"" + toStatus + "\"}"))
        .andExpect(status().isOk());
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
}
