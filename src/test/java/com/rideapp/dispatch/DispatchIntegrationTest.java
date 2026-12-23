package com.rideapp.dispatch;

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
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;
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
 * Integration tests for M3 (rider locations in Redis GEO) and M4 (dispatch
 * offers: nearest online rider, capacity gating, 30s TTL, late accept).
 * Actors are seeded via {@code POST /api/eval/actors} (riders/restaurants with
 * ids + tokens) and {@code POST /api/auth/register} (customers, whose tokens
 * are proven to work on {@code POST /api/orders}). Dispatch scheduling is
 * switched off in tests so offer creation is deterministic; it runs only in
 * production via {@code dispatch.enabled}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
    "eval.hooks-enabled=true",
    "offer.ttl-seconds=1",
    "dispatch.enabled=false"
})
class DispatchIntegrationTest {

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
  private DispatchService dispatch;

  @Autowired
  private StringRedisTemplate redis;

  @BeforeEach
  void resetRedis() {
    // Tests share one Redis; rider GEO pings linger between tests and each test
    // pings at the same coordinates, so reset it for a clean dispatch state.
    redis.execute((RedisCallback<Void>) connection -> {
      connection.serverCommands().flushAll();
      return null;
    });
  }

  /* ---------- M3: rider locations ---------- */

  @Test
  void locationPingAcceptedForOwnRiderId() throws Exception {
    String[] actors = seedActors(1, 1, 2);

    mockMvc.perform(post("/api/riders/" + actors[0] + "/location")
            .header("Authorization", "Bearer " + actors[1])
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"latitude\":12.97,\"longitude\":77.59}"))
        .andExpect(status().isOk());
  }

  @Test
  void locationPingRejectedForAnotherRiderId() throws Exception {
    // Two riders; r2's token used against r1's id must be rejected.
    String[] actors = seedActors(2, 1, 2);

    mockMvc.perform(post("/api/riders/" + actors[0] + "/location")
            .header("Authorization", "Bearer " + actors[3])
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"latitude\":12.97,\"longitude\":77.59}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void locationPingRejectedForCustomer() throws Exception {
    String[] actors = seedActors(1, 1, 2);
    String[] customer = registerCustomer();

    mockMvc.perform(post("/api/riders/" + actors[0] + "/location")
            .header("Authorization", "Bearer " + customer[1])
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"latitude\":12.97,\"longitude\":77.59}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void locationPingRejectedWithBadCoordinates() throws Exception {
    String[] actors = seedActors(1, 1, 2);

    mockMvc.perform(post("/api/riders/" + actors[0] + "/location")
            .header("Authorization", "Bearer " + actors[1])
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"latitude\":null,\"longitude\":77.59}"))
        .andExpect(status().isBadRequest());
  }

  /* ---------- M4: dispatch ---------- */

  @Test
  void offerAndAcceptHappyPath() throws Exception {
    String[] actors = seedActors(1, 1, 2);
    String riderId = actors[0], riderToken = actors[1];
    String restaurantId = actors[2], restaurantToken = actors[3];
    String customerToken = registerCustomer()[1];

    String orderId = placeOrder(customerToken, restaurantId, 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");

    // Rider must be online near the restaurant to be offered the order.
    ping(riderToken, riderId);

    String offerId = offerForOrder(orderId, riderId);

    // The rider can see their pending offer.
    MvcResult offers = mockMvc.perform(get("/api/riders/" + riderId + "/offers")
            .header("Authorization", "Bearer " + riderToken))
        .andExpect(status().isOk()).andReturn();
    JsonNode offersNode = objectMapper.readTree(offers.getResponse().getContentAsString());
    boolean found = false;
    for (JsonNode n : offersNode.path("offers")) {
      if (offerId.equals(n.path("offer_id").asText())
          && orderId.equals(n.path("order_id").asText())) {
        found = true;
        break;
      }
    }
    assertThat(found).isTrue();

    // Accepting the offer assigns the rider and flips the order to ACCEPTED.
    mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
            .header("Authorization", "Bearer " + riderToken))
        .andExpect(status().isOk());

    MvcResult order = mockMvc.perform(get("/api/orders/" + orderId)
            .header("Authorization", "Bearer " + customerToken))
        .andExpect(status().isOk()).andReturn();
    assertThat(objectMapper.readTree(order.getResponse().getContentAsString()).path("status").asText())
        .isEqualTo("ACCEPTED");
    String riderOnOrder = jdbc.queryForObject(
        "SELECT rider_id FROM orders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), String.class);
    assertThat(riderOnOrder).isEqualTo(riderId);
  }

  @Test
  void doubleAcceptOfSameOfferIsRejected() throws Exception {
    // actors: r1, t1, r2, t2, restaurantId, restaurantToken
    String[] actors = seedActors(2, 1, 2);
    String riderId1 = actors[0], riderToken1 = actors[1];
    String riderId2 = actors[2], riderToken2 = actors[3];
    String restaurantId = actors[4], restaurantToken = actors[5];
    String customerToken = registerCustomer()[1];

    String orderId = placeOrder(customerToken, restaurantId, 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");

    ping(riderToken1, riderId1);

    String offerId = offerForOrder(orderId, riderId1);

    // Only the offered rider can accept.
    mockMvc.perform(post("/api/riders/" + riderId2 + "/offers/" + offerId + "/accept")
            .header("Authorization", "Bearer " + riderToken2))
        .andExpect(status().isForbidden());

    // The offered rider accepts once.
    mockMvc.perform(post("/api/riders/" + riderId1 + "/offers/" + offerId + "/accept")
            .header("Authorization", "Bearer " + riderToken1))
        .andExpect(status().isOk());

    // A second accept of the same offer is a 409.
    mockMvc.perform(post("/api/riders/" + riderId1 + "/offers/" + offerId + "/accept")
            .header("Authorization", "Bearer " + riderToken1))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("OFFER_EXPIRED"));

    // Exactly one rider ended up on the order — the first one.
    String riderOnOrder = jdbc.queryForObject(
        "SELECT rider_id FROM orders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), String.class);
    assertThat(riderOnOrder).isEqualTo(riderId1);
  }

  @Test
  void parallelAcceptsOfSameOfferAssignExactlyOneRider() throws Exception {
    String[] actors = seedActors(1, 1, 2);
    String riderId = actors[0], riderToken = actors[1];
    String restaurantToken = actors[3];
    String customerToken = registerCustomer()[1];

    String orderId = placeOrder(customerToken, actors[2], 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");
    ping(riderToken, riderId);

    String offerId = offerForOrder(orderId, riderId);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<CompletableFuture<Void>> futures = List.of(
          CompletableFuture.runAsync(() -> accept(dispatch, offerId, riderId), pool),
          CompletableFuture.runAsync(() -> accept(dispatch, offerId, riderId), pool));
      CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    } finally {
      pool.shutdownNow();
    }

    // One success (offer consumed), exactly one rider on the order.
    Integer ridersOnOrder = jdbc.queryForObject(
        "SELECT count(1) FROM orders WHERE id = CAST(:id AS uuid) AND rider_id IS NOT NULL",
        new MapSqlParameterSource().addValue("id", orderId), Integer.class);
    assertThat(ridersOnOrder).isEqualTo(1);
    Integer active = jdbc.queryForObject(
        "SELECT active_orders FROM riders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", riderId), Integer.class);
    assertThat(active).isEqualTo(1);
  }

  @Test
  void capacityRespectedAcrossTwoOrders() throws Exception {
    // Two riders, capacity 1 each; two orders at the same restaurant — each
    // rider gets exactly one order because reserved+active < capacity is
    // checked under the rider row lock.
    // actors: r1, t1, r2, t2, restaurantId, restaurantToken
    String[] actors = seedActors(2, 1, 1);
    String r1 = actors[0], t1 = actors[1];
    String r2 = actors[2], t2 = actors[3];
    String restaurantId = actors[4], restaurantToken = actors[5];
    String customerToken = registerCustomer()[1];

    String id1 = placeOrder(customerToken, restaurantId, 1000);
    String id2 = placeOrder(customerToken, "key2", restaurantId, 1500);
    succeededWebhook(id1, 1000);
    succeededWebhook(id2, 1500);
    acceptStatus(restaurantToken, id1, "ACCEPTED");
    acceptStatus(restaurantToken, id1, "READY");
    acceptStatus(restaurantToken, id2, "ACCEPTED");
    acceptStatus(restaurantToken, id2, "READY");

    ping(t1, r1);
    ping(t2, r2);

    // Dispatcher hands both orders out; the second skip any rider at capacity.
    String o1 = dispatch.offerOrder(id1, null)
        .orElseThrow(() -> new AssertionError("no offer for " + id1));
    String o2 = dispatch.offerOrder(id2, null)
        .orElseThrow(() -> new AssertionError("no offer for " + id2));
    String riderOfO1 = offerRider(id1, r1, r2);
    String riderOfO2 = offerRider(id2, r1, r2);
    assertThat(riderOfO1).isNotEqualTo(riderOfO2);

    acceptDispatch(tokenOf(r1, t1, r2, t2, riderOfO1), riderOfO1, o1);
    acceptDispatch(tokenOf(r1, t1, r2, t2, riderOfO2), riderOfO2, o2);

    // Neither rider may exceed capacity: 1 active order each.
    for (String rider : List.of(r1, r2)) {
      Integer active = jdbc.queryForObject(
          "SELECT active_orders FROM riders WHERE id = CAST(:id AS uuid)",
          new MapSqlParameterSource().addValue("id", rider), Integer.class);
      assertThat(active).isEqualTo(1);
    }
  }

  /** Why: find which rider holds the pending offer for the order. */
  private String offerRider(String orderId, String... riders) {
    for (String rider : riders) {
      for (var o : dispatch.pendingOffersForRider(rider)) {
        if (orderId.equals(o.orderId())) {
          return rider;
        }
      }
    }
    throw new AssertionError("no pending offer for order " + orderId);
  }

  /** Why: pick the token matching the rider that owns the offer. */
  private String tokenOf(String r1, String t1, String r2, String t2, String rider) {
    return rider.equals(r1) ? t1 : t2;
  }

  @Test
  void offlineRiderIsSkippedWhenOffering() throws Exception {
    String[] actors = seedActors(1, 1, 1);
    String riderId = actors[0], riderToken = actors[1];
    String customerToken = registerCustomer()[1];

    String orderId = placeOrder(customerToken, actors[2], 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(actors[3], orderId, "ACCEPTED");
    acceptStatus(actors[3], orderId, "READY");

    // Rider never pinged their location → treated as offline → no offer.
    assertThat(dispatch.offerOrder(orderId, null)).isEmpty();

    // Once the rider pings, an offer gets created.
    ping(riderToken, riderId);
    assertThat(dispatch.offerOrder(orderId, null)).isPresent();
  }

  @Test
  void lateAcceptAfterTtlIsRejected() throws Exception {
    String[] actors = seedActors(1, 1, 1);
    String riderId = actors[0], riderToken = actors[1];
    String customerToken = registerCustomer()[1];

    String orderId = placeOrder(customerToken, actors[2], 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(actors[3], orderId, "ACCEPTED");
    acceptStatus(actors[3], orderId, "READY");
    ping(riderToken, riderId);

    String offerId = offerForOrder(orderId, riderId);

    // TTL is 1 second in tests; wait past it.
    Thread.sleep(1300);
    mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
            .header("Authorization", "Bearer " + riderToken))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error.code").value("LATE_ACCEPT"));
  }

  @Test
  void noOfferForNonReadyOrder() throws Exception {
    String[] actors = seedActors(1, 1, 1);
    String customerToken = registerCustomer()[1];

    String orderId = placeOrder(customerToken, actors[2], 2000);
    assertThat(dispatch.offerOrder(orderId, null)).isEmpty();
  }

  /* ---------- helpers ---------- */

  /** Why: seed riders + restaurants via the eval hook; returns
   *  riderId, riderToken, rider2Id, rider2Token, ..., restaurantId, restaurantToken. */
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

  /** Why: register a customer through the public auth endpoint — its token is
   *  guaranteed to work on POST /api/orders (same path the green order tests use). */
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
    return placeOrder(customerToken, "key-" + UUID.randomUUID(), restaurantId, total);
  }

  private String placeOrder(String customerToken, String key, String restaurantId, int total) throws Exception {
    Map<String, Object> body = Map.of(
        "restaurantId", restaurantId,
        "items", "[{\"name\":\"item\",\"qty\":1,\"price\":" + total + "}]",
        "dropLat", 12.97, "dropLng", 77.59, "total", total);
    MvcResult result = mockMvc.perform(post("/api/orders")
            .header("Authorization", "Bearer " + customerToken)
            .header("Idempotency-Key", key)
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

  /** Why: obtain a pending offer for the order, waiting briefly for the
   *  (dormant in tests) dispatcher in case it raced ahead of us. */
  private String offerForOrder(String orderId, String riderId) throws Exception {
    var offered = dispatch.offerOrder(orderId, null);
    if (offered.isPresent()) {
      return offered.get();
    }
    long deadline = System.currentTimeMillis() + 3000;
    while (System.currentTimeMillis() < deadline) {
      Thread.sleep(200);
      for (var o : dispatch.pendingOffersForRider(riderId)) {
        if (orderId.equals(o.orderId())) {
          return o.offerId();
        }
      }
    }
    throw new AssertionError("no offer was created for order " + orderId);
  }

  private void acceptDispatch(String token, String riderId, String offerId) throws Exception {
    mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
            .header("Authorization", "Bearer " + token))
        .andExpect(status().isOk());
  }

  private static void accept(DispatchService dispatch, String offerId, String riderId) {
    try {
      dispatch.acceptOffer(offerId, riderId);
    } catch (Exception expected) {
      // The loser of the race gets a 409-style WebException.
    }
  }
}
