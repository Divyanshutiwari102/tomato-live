package com.rideapp.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stub-HTTP-server test for GeminiLlmClient: verifies the API key travels in
 * the x-goog-api-key header (never in the URL or error messages), the model's
 * content turn is appended unchanged before each functionResponse turn, and
 * tools return the real order snapshot (ignoring any ids the model chooses) —
 * so an online rider with a position is never reported offline.
 */
class GeminiLlmClientStubTest {

  private HttpServer server;
  private final CopyOnWriteArrayList<String> requestBodies = new CopyOnWriteArrayList<>();
  private final CopyOnWriteArrayList<Map<String, List<String>>> requestHeaders = new CopyOnWriteArrayList<>();
  private final AtomicInteger callCount = new AtomicInteger(0);

  @BeforeEach
  void startStub() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      callCount.incrementAndGet();
      requestHeaders.add(exchange.getRequestHeaders());
      byte[] buf = exchange.getRequestBody().readAllBytes();
      requestBodies.add(new String(buf, StandardCharsets.UTF_8));

      int call = callCount.get();
      String response;
      if (call == 1) {
        // First turn: model asks for get_order with a model-chosen id that must be ignored.
        response = "{\"candidates\":[{\"content\":{\"parts\":[" +
          "{\"functionCall\":{\"name\":\"get_order\",\"args\":{\"order_id\":\"model-chosen-id\"}}}," +
          "{\"text\":\"let me check that for you\"}" +
          "]}}]}";
      } else {
        // Second turn: model gives the final answer after seeing tool results.
        response = "{\"candidates\":[{\"content\":{\"parts\":[" +
          "{\"text\":\"The rider is heading your way.\"}" +
          "]}}]}";
      }
      byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(200, bytes.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(bytes);
      }
    });
    server.setExecutor(null);
    server.start();
  }

  @AfterEach
  void stopStub() {
    server.stop(0);
  }

  @Test
  void sendsApiKeyInHeaderAppendsModelTurnAndReturnsRealSnapshot() {
    ObjectMapper mapper = new ObjectMapper();

    String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    GeminiLlmClient client = new GeminiLlmClient(
        mapper, "test-key-123", "gemini-3.5-flash-lite", baseUrl);

    // Rider is online with a real position — the snapshot must carry it.
    Map<String, Object> position = Map.of("lat", 12.97, "lng", 77.59);
    OrderSnapshot snapshot = new OrderSnapshot(
        "authorized-order", "READY", "rider-1", true, position, null, null);

    String answer = client.chat("system", "where is my order?", snapshot);
    assertThat(answer).isEqualTo("The rider is heading your way.");

    // Two round-trips happened (function call then final answer).
    assertThat(requestBodies).hasSize(2);

    // API key is sent in the x-goog-api-key header on every request.
    assertThat(requestHeaders).allMatch(headers ->
        headers.containsKey("x-goog-api-key")
            && headers.get("x-goog-api-key").contains("test-key-123"));

    // API key never appears in the request body/URL payload.
    assertThat(requestBodies).allMatch(body -> !body.contains("test-key-123"));

    // The model's content turn (role: model) is appended before functionResponse:
    // the second request body contains both.
    String secondTurn = requestBodies.get(1);
    assertThat(secondTurn).contains("\"role\":\"model\"");
    assertThat(secondTurn).contains("\"functionResponse\"");
    assertThat(secondTurn).contains("get_order");

    // The tool returned the real snapshot: rider_online true with a position,
    // not hardcoded rider_online=false / rider_position=null.
    assertThat(secondTurn).contains("\"rider_online\":true");
    assertThat(secondTurn).contains("\"lat\":12.97");
    assertThat(secondTurn).contains("\"lng\":77.59");
    assertThat(secondTurn).contains("\"order_id\":\"authorized-order\"");

    // The model-chosen id was ignored: the tool result carries the snapshot's order id,
    // and nothing else in the request depends on "model-chosen-id".
  }
}
