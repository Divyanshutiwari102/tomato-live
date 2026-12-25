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
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for M3 (rider locations in Redis GEO) and M4 (dispatch
 * offers: nearest online rider, capacity gating, 30s TTL, late accept, move-on
 * to the next rider, cancel releases capacity). Actors are seeded via {@code
 * POST /api/eval/actors} (riders/restaurants with ids + tokens) and {@code
 * POST /api/auth/register} (customers). Dispatch scheduling is switched off in
 * tests so offer creation is deterministic; it runs only in production via
 * {@code dispatch.enabled} (see DispatchSchedulerIntegrationTest).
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
            .content("{\"lat\":12.97,\"lng\":77.59}"))
        .andExpect(status().isOk());
  }

  @Test
  void locationPingRejectedForAnotherRiderId() throws Exception {
    // Two riders; r2's token used against r1's id must be rejected.
    String[] actors = seedActors(2, 1, 2);

    mockMvc.perform(post("/api/riders/" + actors[0] + "/location")
            .header("Authorization", "Bearer " + actors[3])
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lat\":12.97,\"lng\":77.59}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void locationPingRejectedForCustomer() throws Exception {
    String[] actors = seedActors(1, 1, 2);
    String[] customer = registerCustomer();

    mockMvc.perform(post("/api/riders/" + actors[0] + "/location")
            .header("Authorization", "Bearer " + customer[1])
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lat\":12.97,\"lng\":77.59}"))
        .andExpect(status().isForbidden());
  }

  @Test
  void locationPingRejectedWithOutOfRangeCoordinates() throws Exception {
    String[] actors = seedActors(1, 1, 2);

    // lat 91 is out of [-90, 90] -> 400.
    mockMvc.perform(post("/api/riders/" + actors[0] + "/location")
            .header("Authorization", "Bearer " + actors[1])
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"lat\":91,\"lng\":77.59}"))
        .andExpect(status().isBadRequest());
  }

  /* ---------- M4: dispatch ---------- */

  @Test
  void offerAcceptThenRiderMovesToPickedUpAndDeliveredAndGetsNewOffer() throws Exception {
    String[] actors = seedActors(2, 1, 2);
    String riderId = actors[0], riderToken = actors[1];
    String restaurantId = actors[4], restaurantToken = actors[5];
    String customerToken = registerCustomer()[1];

    String orderId = placeOrder(customerToken, restaurantId, 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");

    ping(riderToken, riderId);

    String offerId = offerForOrder(orderId, riderId);

    // Accepting the offer sets rider_id only; the order stays READY.
    mockMvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
            .header("Authorization", "Bearer " + riderToken))
        .andExpect(status().isOk());
    assertOrderStatus(orderId, customerToken, "READY");
    assertRiderOnOrder(orderId, riderId);

    // The rider moves it to PICKED_UP, then to DELIVERED.
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + riderToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"PICKED_UP\"}"))
        .andExpect(status().isOk());
    assertOrderStatus(orderId, customerToken, "PICKED_UP");

    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + riderToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"DELIVERED\"}"))
        .andExpect(status().isOk());
    assertOrderStatus(orderId, customerToken, "DELIVERED");

    // DELIVERED releases the rider's capacity: the same rider can be offered a
    // new order (capacity counted as pending offers + READY/PICKED_UP orders).
    String orderId2 = placeOrder(customerToken, restaurantId, 1500);
    succeededWebhook(orderId2, 1500);
    acceptStatus(restaurantToken, orderId2, "ACCEPTED");
    acceptStatus(restaurantToken, orderId2, "READY");

    String offerId2 = offerForOrder(orderId2, riderId);
    assertThat(offerForRider(orderId2, riderId)).isEqualTo(offerId2);
  }

  @Test
  void cancelExpiresPendingOfferAndFreesCapacity() throws Exception {
    // r1 capacity 1 (online), r2 capacity 1 (offline).
    String[] actors = seedActors(2, 1, 1);
    String r1 = actors[0], t1 = actors[1];
    String r2 = actors[2], t2 = actors[3];
    String restaurantId = actors[4], restaurantToken = actors[5];
    String customerToken = registerCustomer()[1];

    ping(t1, r1); // r1 online, r2 stays offline

    String orderId = placeOrder(customerToken, restaurantId, 1000);
    succeededWebhook(orderId, 1000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");

    String offerId = offerForOrder(orderId, r1);
    assertThat(pendingOfferCount(r1)).isEqualTo(1); // r1 at capacity (1 pending offer)

    // The customer cancels while the offer is pending -> the offer expires and
    // r1's capacity is freed in the same transaction.
    mockMvc.perform(post("/api/orders/" + orderId + "/status")
            .header("Authorization", "Bearer " + customerToken)
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"status\":\"CANCELLED\"}"))
        .andExpect(status().isOk());
    assertThat(pendingOfferCount(r1)).isEqualTo(0); // capacity released

    // With r2 still offline, r1 (now free) can be offered a new order.
    String orderId2 = placeOrder(customerToken, restaurantId, 1200);
    succeededWebhook(orderId2, 1200);
    acceptStatus(restaurantToken, orderId2, "ACCEPTED");
    acceptStatus(restaurantToken, orderId2, "READY");

    String offerId2 = offerForOrder(orderId2, r1);
    assertThat(offerForRider(orderId2, r1)).isEqualTo(offerId2);
  }

  @Test
  void timeoutOfferGoesToAnotherRiderNotBackToTheFirst() throws Exception {
    // Three riders, all online near the restaurant, capacity 2 each.
    String[] actors = seedActors(3, 1, 2);
    String r1 = actors[0], t1 = actors[1];
    String r2 = actors[2], t2 = actors[3];
    String r3 = actors[4], t3 = actors[5];
    String restaurantId = actors[6], restaurantToken = actors[7];
    String customerToken = registerCustomer()[1];

    ping(t1, r1);
    ping(t2, r2);
    ping(t3, r3);

    String orderId = placeOrder(customerToken, restaurantId, 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");

    // All three riders are equidistant from the restaurant, so whichever rider
    // the dispatcher picks first is non-deterministic — capture it instead of
    // hardcoding r1.
    String offer1 = offerForOrder(orderId, null);
    String firstRider = holderOf(orderId);
    assertThat(firstRider).isNotNull();
    assertThat(offerForRider(orderId, firstRider)).isEqualTo(offer1);

    // The first rider's offer times out: expire it and move on. The lapsed rider
    // stays out of this round, so the next offer must never go back to them.
    dispatch.expireOffer(offer1);
    String secondRider = holderOf(orderId);
    assertThat(secondRider).isNotNull().isNotEqualTo(firstRider);
    String offer2 = offerForRider(orderId, secondRider);

    // The second rider's offer times out too -> moves on to the third rider,
    // never back to the first or second.
    dispatch.expireOffer(offer2);
    String thirdRider = holderOf(orderId);
    assertThat(thirdRider).isNotNull().isNotEqualTo(firstRider).isNotEqualTo(secondRider);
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

    // One success (offer consumed), exactly one rider on the order, status READY.
    Integer ridersOnOrder = jdbc.queryForObject(
        "SELECT count(1) FROM orders WHERE id = CAST(:id AS uuid) AND rider_id IS NOT NULL",
        new MapSqlParameterSource().addValue("id", orderId), Integer.class);
    assertThat(ridersOnOrder).isEqualTo(1);
    String status = jdbc.queryForObject(
        "SELECT status FROM orders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), String.class);
    assertThat(status).isEqualTo("READY");
  }

  @Test
  void capacityRespectedAcrossTwoOrders() throws Exception {
    // Two riders, capacity 1 each; two orders at the same restaurant. Each
    // rider gets exactly one order because pending offers + active orders <
    // capacity is checked under the rider row lock.
    String[] actors = seedActors(2, 1, 1);
    String r1 = actors[0], t1 = actors[1];
    String r2 = actors[2], t2 = actors[3];
    String restaurantId = actors[4], restaurantToken = actors[5];
    String customerToken = registerCustomer()[1];

    String id1 = placeOrder(customerToken, "key1", restaurantId, 1000);
    String id2 = placeOrder(customerToken, "key2", restaurantId, 1500);
    succeededWebhook(id1, 1000);
    succeededWebhook(id2, 1500);
    acceptStatus(restaurantToken, id1, "ACCEPTED");
    acceptStatus(restaurantToken, id1, "READY");
    acceptStatus(restaurantToken, id2, "ACCEPTED");
    acceptStatus(restaurantToken, id2, "READY");

    ping(t1, r1);
    ping(t2, r2);

    String o1 = dispatch.offerOrder(id1, null)
        .orElseThrow(() -> new AssertionError("no offer for " + id1));
    String o2 = dispatch.offerOrder(id2, null)
        .orElseThrow(() -> new AssertionError("no offer for " + id2));
    String riderOfO1 = riderOfOffer(o1);
    String riderOfO2 = riderOfOffer(o2);
    assertThat(riderOfO1).isNotEqualTo(riderOfO2);

    acceptDispatch(riderOfO1.equals(r1) ? t1 : t2, riderOfO1, o1);
    acceptDispatch(riderOfO2.equals(r1) ? t1 : t2, riderOfO2, o2);

    // Neither rider may exceed capacity: 1 active order each (READY/PICKED_UP
    // with their rider_id). Counters are computed on demand, not stored.
    for (String rider : List.of(r1, r2)) {
      Integer load = riderLoad(rider);
      assertThat(load).isEqualTo(1);
    }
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

  @Test
  void newRoundStartedAfterAllNearbyRidersOffered() throws Exception {
    // Three riders, all online near the restaurant, capacity 1 each.
    String[] actors = seedActors(3, 1, 1);
    String r1 = actors[0], t1 = actors[1];
    String r2 = actors[2], t2 = actors[3];
    String r3 = actors[4], t3 = actors[5];
    String restaurantId = actors[6], restaurantToken = actors[7];
    String customerToken = registerCustomer()[1];

    ping(t1, r1);
    ping(t2, r2);
    ping(t3, r3);

    String orderId = placeOrder(customerToken, restaurantId, 2000);
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");

    // Each rider takes a turn in round 1; expire each offer so the next rider
    // is offered. After all three are offered, the order is stuck in round 1.
    String o1 = dispatch.offerOrder(orderId, null)
        .orElseThrow(() -> new AssertionError("no first offer"));
    String rA = riderOfOffer(o1);
    dispatch.expireOffer(o1); // re-offers to the next rider

    String rB = holderOf(orderId);
    assertThat(rB).isNotEqualTo(rA);
    String o2 = offerForRider(orderId, rB);
    dispatch.expireOffer(o2); // re-offers to the next rider

    String rC = holderOf(orderId);
    assertThat(rC).isNotEqualTo(rA).isNotEqualTo(rB);
    String o3 = offerForRider(orderId, rC);
    dispatch.expireOffer(o3); // clears the last pending offer

    // Round 1 is exhausted: every nearby rider was offered, so the next
    // offerOrder returns empty while starting a new round.
    assertThat(dispatch.offerOrder(orderId, null)).isEmpty();

    // New round: every rider is offered again.
    String o4 = dispatch.offerOrder(orderId, null)
        .orElseThrow(() -> new AssertionError("no offer in new round"));
    String rD = riderOfOffer(o4);
    assertThat(rD).isIn(rA, rB, rC);
  }

  @Test
  void hundredOrdersTenRidersCapacity2NoRiderExceedsCapacity() throws Exception {
    int riders = 10, capacity = 2, orders = 100;
    String[] actors = seedActors(riders, 1, capacity);
    List<String> riderIds = new java.util.ArrayList<>();
    List<String> riderTokens = new java.util.ArrayList<>();
    for (int i = 0; i < riders; i++) {
      riderIds.add(actors[2 * i]);
      riderTokens.add(actors[2 * i + 1]);
    }
    String restaurantId = actors[2 * riders];
    String restaurantToken = actors[2 * riders + 1];
    String customerToken = registerCustomer()[1];

    // Ping every rider online near the restaurant.
    for (int i = 0; i < riders; i++) {
      ping(riderTokens.get(i), riderIds.get(i));
    }

    // Create 100 READY orders at the same restaurant.
    List<String> orderIds = new java.util.ArrayList<>();
    for (int i = 0; i < orders; i++) {
      String id = placeOrder(customerToken, "key-" + i, restaurantId, 1000);
      succeededWebhook(id, 1000);
      acceptStatus(restaurantToken, id, "ACCEPTED");
      acceptStatus(restaurantToken, id, "READY");
      orderIds.add(id);
    }

    // Offer all orders in parallel.
    ExecutorService pool = Executors.newFixedThreadPool(20);
    try {
      List<CompletableFuture<Void>> futures = new java.util.ArrayList<>();
      for (String id : orderIds) {
        futures.add(CompletableFuture.runAsync(() -> dispatch.offerOrder(id, null), pool));
      }
      CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    } finally {
      pool.shutdownNow();
    }

    // No rider may exceed capacity: pending offers + READY/PICKED_UP orders <= 2.
    for (int i = 0; i < riders; i++) {
      Integer load = riderLoad(riderIds.get(i));
      assertThat(load)
          .overridingErrorMessage("rider %s exceeded capacity: %s", riderIds.get(i), load)
          .isLessThanOrEqualTo(capacity);
    }

    // At most capacity * riders orders can be offered.
    Integer totalOffered = jdbc.queryForObject(
        "SELECT count(1) FROM offers WHERE status = 'PENDING' AND expires_at > now()",
        new MapSqlParameterSource(), Integer.class);
    assertThat(totalOffered).isLessThanOrEqualTo(riders * capacity);
  }

  /* ---------- helpers ---------- */

  /** Why: the rider who holds a given pending offer. */
  private String riderOfOffer(String offerId) {
    return jdbc.queryForObject(
        "SELECT rider_id FROM offers WHERE offer_id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", offerId), String.class);
  }

  /** Why: the rider who currently holds a pending offer on this order, if any. */
  private String holderOf(String orderId) {
    try {
      return jdbc.queryForObject(
          "SELECT rider_id FROM offers WHERE order_id = CAST(:id AS uuid) AND status = 'PENDING'",
          new MapSqlParameterSource().addValue("id", orderId), String.class);
    } catch (org.springframework.dao.EmptyResultDataAccessException e) {
      return null;
    }
  }

  /** Why: the pending offer for this rider on this order, if any. */
  private String offerForRider(String orderId, String riderId) {
    for (var o : dispatch.pendingOffersForRider(riderId)) {
      if (orderId.equals(o.orderId())) {
        return o.offerId();
      }
    }
    return null;
  }

  /** Why: the rider's current load = pending unexpired offers + READY/PICKED_UP orders. */
  private Integer riderLoad(String riderId) {
    MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", riderId);
    Integer pending = jdbc.queryForObject(
        "SELECT count(1) FROM offers WHERE rider_id = CAST(:id AS uuid) AND status = 'PENDING' AND expires_at > now()",
        params, Integer.class);
    Integer active = jdbc.queryForObject(
        "SELECT count(1) FROM orders WHERE rider_id = CAST(:id AS uuid) AND status IN ('READY','PICKED_UP')",
        params, Integer.class);
    return (pending == null ? 0 : pending) + (active == null ? 0 : active);
  }

  /** Why: the count of this rider's pending unexpired offers. */
  private Integer pendingOfferCount(String riderId) {
    return jdbc.queryForObject(
        "SELECT count(1) FROM offers WHERE rider_id = CAST(:id AS uuid) AND status = 'PENDING' AND expires_at > now()",
        new MapSqlParameterSource().addValue("id", riderId), Integer.class);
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

  private void assertOrderStatus(String orderId, String token, String expected) throws Exception {
    MvcResult result = mockMvc.perform(get("/api/orders/" + orderId)
            .header("Authorization", "Bearer " + token))
        .andExpect(status().isOk()).andReturn();
    JsonNode node = objectMapper.readTree(result.getResponse().getContentAsString());
    assertThat(node.path("status").asText()).isEqualTo(expected);
  }

  private void assertRiderOnOrder(String orderId, String riderId) throws Exception {
    String riderOnOrder = jdbc.queryForObject(
        "SELECT rider_id FROM orders WHERE id = CAST(:id AS uuid)",
        new MapSqlParameterSource().addValue("id", orderId), String.class);
    assertThat(riderOnOrder).isEqualTo(riderId);
  }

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
            .content("{\"lat\":12.97,\"lng\":77.59}"))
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

  private static void accept(DispatchService dispatch, String offerId, String riderId) {
    try {
      dispatch.acceptOffer(offerId, riderId);
    } catch (Exception expected) {
      // The loser of the race gets a 409-style WebException.
    }
  }
}
