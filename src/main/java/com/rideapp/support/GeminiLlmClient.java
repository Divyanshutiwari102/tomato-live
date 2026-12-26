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
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
 * The API key is sent in the x-goog-api-key header, never in the URL or error
 * messages. Tools only read the order already authorized for this request
 * (and its rider), ignoring any ids the model chooses. Registered only when
 * llm.api-key is set; without it SupportService answers from a deterministic
 * template, so the feature degrades gracefully without a model key and never
 * blocks context startup.
 */
@Service
@ConditionalOnProperty(name = "llm.api-key", matchIfMissing = false)
public class GeminiLlmClient implements LlmClient {

  private static final Logger log = LoggerFactory.getLogger(GeminiLlmClient.class);
  private static final String API_KEY_HEADER = "x-goog-api-key";

  private static final int CONNECT_TIMEOUT_SECONDS = 10;
  private static final int MAX_ROUNDS = 3;

  private final ObjectMapper objectMapper;
  private final OrderService orderService;
  private final RiderLocationService locationService;
  private final HttpClient http;
  private final String apiKey;
  private final String model;
  private final String baseUrl;

  public GeminiLlmClient(OrderService orderService, RiderLocationService locationService,
                         ObjectMapper objectMapper,
                         @Value("${llm.api-key:}") String apiKey,
                         @Value("${llm.model:gemini-3.5-flash-lite}") String model,
                         @Value("${llm.base-url:https://generativelanguage.googleapis.com/v1beta}") String baseUrl) {
    this.http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(CONNECT_TIMEOUT_SECONDS))
        .build();
    this.orderService = orderService;
    this.locationService = locationService;
    this.objectMapper = objectMapper;
    this.apiKey = apiKey;
    this.model = model;
    this.baseUrl = baseUrl == null || baseUrl.isBlank()
        ? "https://generativelanguage.googleapis.com/v1beta" : baseUrl;
  }

  @Override
  public String chat(String system, String user, String orderId) {
    if (apiKey == null || apiKey.isBlank()) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "no LLM API key configured");
    }
    try {
      List<Map<String, Object>> declarations = new ArrayList<>();
      declarations.add(Map.of(
          "name", "get_order",
          "description", "Look up the authorized order's current snapshot: id, status, rider, total, and drop-off location.",
          "parameters", Map.of("type", "object", "properties",
              Map.of("order_id", Map.of("type", "string")), "required", List.of("order_id"))));
      declarations.add(Map.of(
          "name", "get_rider_position",
          "description", "Look up the authorized order's rider last known position (lat/lng), or not found if never pinged.",
          "parameters", Map.of("type", "object", "properties",
              Map.of("rider_id", Map.of("type", "string")), "required", List.of("rider_id"))));
      List<Map<String, Object>> tools = new ArrayList<>();
      tools.add(Map.of("functionDeclarations", declarations));
      Map<String, Object> toolConfig = Map.of("functionCallingConfig", Map.of("mode", "AUTO"));

      // Tools only read the order already authorized for this request (and its
      // rider); any ids the model chooses are ignored. Look it up once so the
      // tool reuses the same row instead of hitting the DB again.
      OrderRow authorizedOrder = null;
      String authorizedRiderId = null;
      try {
        authorizedOrder = orderService.findById(orderId);
        authorizedRiderId = authorizedOrder.riderId();
      } catch (Exception ignored) {
        // order not found; the tool will report not-found to the model
      }

      // Conversation turns: user question, then model turn + tool results round
      // by round. The model's content is appended unchanged (including thought /
      // thoughtSignature parts) before the functionResponse turn.
      List<Object> turns = new ArrayList<>();
      turns.add(Map.of("role", "user", "parts", List.of(Map.of("text", user))));

      String url = baseUrl + "/models/%s:generateContent".formatted(model);

      for (int round = 0; round < MAX_ROUNDS; round++) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("systemInstruction", Map.of("parts", List.of(Map.of("text", system))));
        request.put("contents", turns);
        request.put("tools", tools);
        request.put("toolConfig", toolConfig);

        String response = post(url, request);
        JsonNode node = objectMapper.readTree(response);
        JsonNode candidates = node.path("candidates");
        if (candidates.isMissingNode() || candidates.size() == 0) {
          break;
        }
        JsonNode content = candidates.path(0).path("content");
        if (content.isMissingNode()) {
          break;
        }
        JsonNode parts = content.path("parts");

        List<Map<String, Object>> calls = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        List<Map<String, Object>> modelParts = new ArrayList<>();
        for (JsonNode part : parts) {
          // Preserve the model's parts unchanged (including thought parts /
          // thoughtSignature) — they are never treated as answer text.
          modelParts.add(objectMapper.treeToValue(part, Map.class));
          JsonNode call = part.path("functionCall");
          if (!call.isMissingNode() && call.hasNonNull("name")) {
            Map<String, Object> callMap = new LinkedHashMap<>();
            callMap.put("name", call.path("name").asText());
            if (call.hasNonNull("id")) {
              callMap.put("id", call.path("id").asText(null));
            }
            callMap.put("args", call.path("args"));
            calls.add(callMap);
          } else {
            String t = part.path("text").asText(null);
            if (t != null) {
              text.append(t);
            }
          }
        }
        if (calls.isEmpty()) {
          String answer = text.toString().trim();
          return answer.isEmpty() ? null : answer;
        }

        // Append the model's content turn unchanged before feeding tool results back.
        turns.add(Map.of("role", "model", "parts", modelParts));

        // Execute the requested native tools against real DB/Redis data — only
        // the authorized order and its rider; model-chosen ids are ignored.
        List<Map<String, Object>> resultParts = new ArrayList<>();
        for (Map<String, Object> call : calls) {
          JsonNode result = executeTool((String) call.get("name"), authorizedOrder, authorizedRiderId);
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
  private JsonNode executeTool(String name, OrderRow authorizedOrder, String riderId) {
    try {
      return switch (name) {
        case "get_order" -> orderSnapshot(authorizedOrder); // ignore model's order_id
        case "get_rider_position" -> riderPosition(riderId); // ignore model's rider_id
        default -> objectMapper.createObjectNode().put("error", "unknown tool: " + name);
      };
    } catch (Exception e) {
      log.warn("tool execution failed: {}", name, e);
      return objectMapper.createObjectNode().put("error", "tool execution failed: " + name);
    }
  }

  private JsonNode orderSnapshot(OrderRow order) {
    try {
      return objectMapper.valueToTree(snapshot(order, null, false));
    } catch (Exception e) {
      return objectMapper.createObjectNode().put("error", "order not found");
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

  /** Why: POST to the model endpoint with the API key in the x-goog-api-key header (never URL). */
  private String post(String url, Map<String, Object> request) {
    try {
      String json = objectMapper.writeValueAsString(request);
      HttpRequest req = HttpRequest.newBuilder()
          .uri(URI.create(url))
          .timeout(Duration.ofSeconds(20))
          .header(API_KEY_HEADER, apiKey)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(json))
          .build();
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
        throw new WebException(ErrorCode.INTERNAL_ERROR,
            "LLM call failed: HTTP " + resp.statusCode() + " " + resp.body());
      }
      return resp.body();
    } catch (WebException e) {
      throw e;
    } catch (Exception e) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "LLM call failed: " + e.getMessage());
    }
  }
}
