package com.rideapp.tracking;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.dispatch.DispatchService;
import com.rideapp.payment.PaymentWebhookTestHelper;
import com.rideapp.rider.RiderLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Real-HTTP test for M5 live tracking: opens the SSE stream on
 * GET /api/orders/{id}/track with the JDK HttpClient and reads it end to end:
 * snapshot, location/ETA events, status events, and a clean close. The
 * dispatch scheduler is disabled here so the test assigns the rider through a
 * real offer + accept. Runs against real Postgres + Redis (localhost).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
    "eval.hooks-enabled=true",
    "jwt.ttl-seconds=86400",
    "dispatch.enabled=false"
})
class SseTrackingIntegrationTest {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15");

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
  }

  @Value("${local.server.port}")
  int port;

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

  @Autowired
  private RiderLocationService locationService;

  private final HttpClient client = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(10)).build();

  private String orderId;
  private String customerToken;
  private String riderId;
  private String riderToken;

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
    String restaurantToken = actors[3];
    String[] customer = registerCustomer();
    customerToken = customer[1];

    orderId = placeOrder(customerToken, actors[2]); // the seeded restaurant
    succeededWebhook(orderId, 2000);
    acceptStatus(restaurantToken, orderId, "ACCEPTED");
    acceptStatus(restaurantToken, orderId, "READY");
    // Rider online near the drop so dispatch can offer this order to them.
    locationService.ping(riderId, 12.97, 77.59);
    // Deliberately do NOT assign the rider: the test assigns via a real offer accept.
  }

  @Test
  void snapshotLocationStatusEventsAndCleanCloseOverRealHttp() throws Exception {
    HttpRequest track = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + port + "/api/orders/" + orderId + "/track"))
        .header("Authorization", "Bearer " + customerToken)
        .header("Accept", "text/event-stream")
        .build();

    // Headers arrive as soon as Spring commits the snapshot; the reader then
    // consumes the body lines until the server closes the stream.
    HttpResponse<Stream<String>> response = client.sendAsync(track, BodyHandlers.ofLines())
        .get(30, TimeUnit.SECONDS);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("text/event-stream");

    List<String> lines = new CopyOnWriteArrayList<>();
    CountDownLatch streamEnded = new CountDownLatch(1);
    final Throwable[] readerError = new Throwable[1];
    Thread reader = new Thread(() -> {
      try (Stream<String> lineStream = response.body()) {
        lineStream.forEach(lines::add);
      } catch (Exception e) {
        readerError[0] = e;
      } finally {
        streamEnded.countDown();
      }
    });
    reader.start();

    waitForEvent(lines, "snapshot", 15);

    // Snapshot is for a READY, unassigned order: ETA is computed restaurant -> drop.
    assertSnapshot(lines);

    // Assign the rider through a real offer + accept. The accept handler pushes
    // the rider's latest position (and ETA) to every tracking subscriber.
    String offerId = dispatch.offerOrder(orderId, null)
        .orElseThrow(() -> new AssertionError("no offer was created for order " + orderId));

    assertThat(httpPost("/api/riders/" + riderId + "/offers/" + offerId + "/accept", null, riderToken))
        .isEqualTo(200);

    waitForEvent(lines, "location", 15);

    // Rider moves: another ping produces a fresh location event.
    assertThat(httpPost("/api/riders/" + riderId + "/location",
            objectMapper.writeValueAsString(Map.of("lat", 13.0, "lng", 77.6)), riderToken))
        .isEqualTo(200);
    waitForLocationLng(lines, 77.6, 15);

    // Rider picks up and delivers: status events follow, then the stream closes.
    assertThat(httpPost("/api/orders/" + orderId + "/status", "{\"status\":\"PICKED_UP\"}", riderToken))
        .isEqualTo(200);
    assertThat(httpPost("/api/orders/" + orderId + "/status", "{\"status\":\"DELIVERED\"}", riderToken))
        .isEqualTo(200);

    assertThat(streamEnded.await(20, TimeUnit.SECONDS))
        .overridingErrorMessage("tracking stream did not close cleanly")
        .isTrue();
    if (readerError[0] != null) {
      throw new AssertionError("SSE stream failed before closing", readerError[0]);
    }

    List<SseEvent> events = parseSse(lines);
    assertThat(events).filteredOn(e -> "snapshot".equals(e.event())).hasSize(1);
    JsonNode snapshot = objectMapper.readTree(events.get(0).data());
    assertThat(snapshot.path("status").asText()).isEqualTo("READY");
    assertThat(snapshot.path("eta_seconds").isNumber()).isTrue();

    List<JsonNode> locations = events.stream()
        .filter(e -> "location".equals(e.event()))
        .map(e -> toJson(e.data())).toList();
    assertThat(locations).isNotEmpty();
    locations.forEach(l -> assertThat(l.path("eta_seconds").isNumber()).isTrue());
    assertThat(locations).anyMatch(l -> Math.abs(l.path("lng").asDouble() - 77.6) < 1e-6);

    List<String> statuses = events.stream()
        .filter(e -> "status".equals(e.event()))
        .map(e -> toJson(e.data()).path("status").asText()).toList();
    assertThat(statuses).containsExactly("PICKED_UP", "DELIVERED");
  }

  private int httpPost(String path, String body, String token) throws Exception {
    HttpRequest.Builder builder = HttpRequest.newBuilder()
        .uri(URI.create("http://localhost:" + port + path))
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + token)
        .timeout(Duration.ofSeconds(10));
    if (body == null) {
      builder.POST(HttpRequest.BodyPublishers.noBody());
    } else {
      builder.POST(HttpRequest.BodyPublishers.ofString(body));
    }
    HttpResponse<String> response = client.send(builder.build(), BodyHandlers.ofString());
    return response.statusCode();
  }

  private static void waitForEvent(List<String> lines, String event, long seconds)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(seconds);
    while (System.currentTimeMillis() < deadline) {
      for (String line : lines) {
        if (line.trim().equals("event:" + event)) {
          return;
        }
      }
      Thread.sleep(50);
    }
    throw new AssertionError("no SSE event: " + event + "; lines so far: " + lines);
  }

  private void waitForLocationLng(List<String> lines, double lng, long seconds)
      throws InterruptedException {
    long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(seconds);
    while (System.currentTimeMillis() < deadline) {
      for (SseEvent event : parseSse(lines)) {
        if ("location".equals(event.event())) {
          try {
            JsonNode data = objectMapper.readTree(event.data());
            if (Math.abs(data.path("lng").asDouble() - lng) < 1e-6) {
              return;
            }
          } catch (Exception ignored) {
            // keep waiting
          }
        }
      }
      Thread.sleep(50);
    }
    throw new AssertionError("no location event with lng=" + lng + "; lines so far: " + lines);
  }

  private void assertSnapshot(List<String> lines) {
    List<SseEvent> events = parseSse(lines);
    JsonNode snapshot = events.stream()
        .filter(e -> "snapshot".equals(e.event()))
        .findFirst()
        .map(e -> toJson(e.data()))
        .orElseThrow(() -> new AssertionError("no snapshot event; lines: " + lines));
    assertThat(snapshot.path("status").asText()).isEqualTo("READY");
    assertThat(snapshot.path("eta_seconds").isNumber()).isTrue();
  }

  private static JsonNode toJson(String text) {
    try {
      return objectMapper().readTree(text);
    } catch (Exception e) {
      throw new AssertionError("not JSON: " + text, e);
    }
  }

  private static ObjectMapper objectMapper() {
    return new ObjectMapper();
  }

  /** Why: parse one SSE stream into (event, data) pairs. */
  private static List<SseEvent> parseSse(List<String> lines) {
    List<SseEvent> events = new ArrayList<>();
    String name = null;
    StringBuilder data = new StringBuilder();
    for (String line : lines) {
      if (line.isBlank()) {
        if (name != null || data.length() > 0) {
          events.add(new SseEvent(name, data.toString()));
          name = null;
          data.setLength(0);
        }
      } else if (line.startsWith("event:")) {
        name = line.substring("event:".length()).trim();
      } else if (line.startsWith("data:")) {
        if (data.length() > 0) {
          data.append('\n');
        }
        data.append(line.substring("data:".length()).trim());
      }
      // heartbeat comments ": ..." are ignored
    }
    if (name != null || data.length() > 0) {
      events.add(new SseEvent(name, data.toString()));
    }
    return events;
  }

  private record SseEvent(String event, String data) {}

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

  /** Why: place a PLACED order at the given restaurant, returning its id. */
  private String placeOrder(String customerToken, String restaurantId) throws Exception {
    Map<String, Object> body = Map.of(
        "restaurantId", restaurantId,
        "items", "[{\"name\":\"burger\",\"qty\":1,\"price\":2000}]",
        "dropLat", 12.97, "dropLng", 77.59, "total", 2000);
    var result = mockMvc.perform(post("/api/orders")
            .header("Authorization", "Bearer " + customerToken)
            .header("Idempotency-Key", "sse-" + UUID.randomUUID())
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
    long now = java.time.Instant.now().getEpochSecond();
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
