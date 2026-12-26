package com.rideapp.support;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.order.OrderService;
import com.rideapp.order.OrderService.OrderRow;
import com.rideapp.rider.RiderLocationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.Point;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Calls the Gemini REST API with native function calling (default model
 * gemini-3.5-flash-lite) for M7 support answers. Declares get_order and
 * get_rider_position as native tools, executes the calls the model requests
 * against real DB/Redis data, and returns the final answer. Connect/read
 * timeouts are set so a slow model call never blocks a request thread.
 * Registered only when llm.api-key is set; without it SupportService answers
 * from a deterministic template, so the feature degrades gracefully without a
 * model key and never blocks context startup.
 */
@Service
@ConditionalOnProperty(name = "llm.api-key", matchIfMissing = false)
public class GeminiLlmClient implements LlmClient {

  private static final Logger log = LoggerFactory.getLogger(GeminiLlmClient.class);

  private static final int CONNECT_TIMEOUT_SECONDS = 10;
  private static final int READ_TIMEOUT_SECONDS = 60;
  private static final int MAX_ROUNDS = 3;

  private final RestTemplate rest;
  private final ObjectMapper objectMapper;
  private final OrderService orderService;
  private final RiderLocationService locationService;
  private final String apiKey;
  private final String model;

  public GeminiLlmClient(OrderService orderService, RiderLocationService locationService,
                         ObjectMapper objectMapper,
                         @Value("${llm.api-key:}") String apiKey,
                         @Value("${llm.model:gemini-3.5-flash-lite}") String model) {
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout((int) Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS).toMillis());
    factory.setReadTimeout((int) Duration.ofSeconds(READ_TIMEOUT_SECONDS).toMillis());
    this.rest = new RestTemplate(factory);
    this.orderService = orderService;
    this.locationService = locationService;
    this.objectMapper = objectMapper;
    this.apiKey = apiKey;
    this.model = model;
  }

  @Override
  public String chat(String system, String user) {
    if (apiKey == null || apiKey.isBlank()) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "no LLM API key configured");
    }
    try {
      List<Map<String, Object>> declarations = new ArrayList<>();
      declarations.add(Map.of(
          "name", "get_order",
          "description", "Look up an order's current snapshot: id, status, rider, total, and drop-off location.",
          "parameters", Map.of("type", "object", "properties",
              Map.of("order_id", Map.of("type", "string")), "required", List.of("order_id"))));
      declarations.add(Map.of(
          "name", "get_rider_position",
          "description", "Look up a rider's last known position (lat/lng), or not found if never pinged.",
          "parameters", Map.of("type", "object", "properties",
              Map.of("rider_id", Map.of("type", "string")), "required", List.of("rider_id"))));
      List<Map<String, Object>> tools = new ArrayList<>();
      tools.add(Map.of("functionDeclarations", declarations));
      Map<String, Object> toolConfig = Map.of("functionCallingConfig", Map.of("mode", "AUTO"));

      // Conversation turns: user question, then tool results fed back round by round.
      List<Object> turns = new ArrayList<>();
      turns.add(Map.of("role", "user", "parts", List.of(Map.of("text", user))));
      Map<String, Object> request = new LinkedHashMap<>();
      request.put("systemInstruction", Map.of("parts", List.of(Map.of("text", system))));
      request.put("contents", turns);
      request.put("tools", tools);
      request.put("toolConfig", toolConfig);

      String url = "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent?key=%s"
          .formatted(model, apiKey);

      for (int round = 0; round < MAX_ROUNDS; round++) {
        String response = rest.postForObject(url, request, String.class);
        JsonNode node = objectMapper.readTree(response);
        JsonNode parts = node.path("candidates").path(0).path("content").path("parts");

        List<Map<String, Object>> calls = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) {
          JsonNode call = part.path("functionCall");
          if (!call.isMissingNode() && call.hasNonNull("name")) {
            calls.add(Map.of(
                "id", call.path("id").asText(null),
                "name", call.path("name").asText(),
                "args", call.path("args")));
          } else {
            String t = part.path("text").asText(null);
            if (t != null) {
              text.append(t);
            }
            // Other part types (e.g. "thought") are ignored; they are never
            // treated as the answer text.
          }
        }
        if (calls.isEmpty()) {
          String answer = text.toString().trim();
          return answer.isEmpty() ? null : answer;
        }

        // Execute the requested native tools and feed the results back as the
        // next turn, so the model produces the final grounded answer.
        List<Map<String, Object>> resultParts = new ArrayList<>();
        for (Map<String, Object> call : calls) {
          JsonNode result = executeTool((String) call.get("name"), (JsonNode) call.get("args"));
          Map<String, Object> functionResponse = new LinkedHashMap<>();
          if (call.get("id") != null) {
            functionResponse.put("id", call.get("id"));
          }
          functionResponse.put("name", call.get("name"));
          functionResponse.put("response", Map.of("result", result));
          resultParts.add(Map.of("functionResponse", functionResponse));
        }
        turns.add(Map.of("role", "user", "parts", resultParts));
      }
      return null; // model kept requesting tools -> give up, caller uses template
    } catch (WebException e) {
      throw e;
    } catch (Exception e) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "LLM call failed: " + e.getMessage());
    }
  }

  /** Why: execute one native tool call against real DB/Redis data and return the result. */
  private JsonNode executeTool(String name, JsonNode args) {
    try {
      return switch (name) {
        case "get_order" -> orderSnapshot(orderIdOf(args));
        case "get_rider_position" -> riderPosition(riderIdOf(args));
        default -> objectMapper.createObjectNode().put("error", "unknown tool: " + name);
      };
    } catch (Exception e) {
      log.warn("tool execution failed: {}", name, e);
      return objectMapper.createObjectNode().put("error", "tool execution failed: " + name);
    }
  }

  private static String orderIdOf(JsonNode args) {
    return args == null ? null : args.path("order_id").asText(null);
  }

  private static String riderIdOf(JsonNode args) {
    return args == null ? null : args.path("rider_id").asText(null);
  }

  private JsonNode orderSnapshot(String orderId) {
    if (orderId == null || orderId.isBlank()) {
      return objectMapper.createObjectNode().put("error", "order_id is required");
    }
    try {
      return objectMapper.valueToTree(snapshot(orderService.findById(orderId), null, false));
    } catch (Exception e) {
      return objectMapper.createObjectNode().put("error", "order not found: " + orderId);
    }
  }

  private JsonNode riderPosition(String riderId) {
    if (riderId == null || riderId.isBlank()) {
      return objectMapper.createObjectNode().put("error", "rider_id is required");
    }
    Point position = locationService.position(riderId);
    if (position == null) {
      return objectMapper.createObjectNode().put("rider_id", riderId).putNull("position");
    }
    return objectMapper.createObjectNode()
        .put("rider_id", riderId)
        .put("lat", position.getY())
        .put("lng", position.getX());
  }

  private Map<String, Object> snapshot(OrderRow order,
                                       Map<String, Object> riderPosition, boolean riderOnline) {
    Map<String, Object> out = new LinkedHashMap<>();
    if (order == null) {
      out.put("order_id", null);
      out.put("status", null);
      out.put("rider_online", false);
      out.put("rider_position", null);
      return out;
    }
    out.put("order_id", order.id());
    out.put("status", order.status());
    out.put("customer_id", order.customerId());
    out.put("restaurant_id", order.restaurantId());
    out.put("rider_id", order.riderId());
    out.put("total", order.total());
    out.put("drop_lat", order.dropLat());
    out.put("drop_lng", order.dropLng());
    out.put("rider_online", riderOnline);
    out.put("rider_position", riderPosition);
    return out;
  }
}
