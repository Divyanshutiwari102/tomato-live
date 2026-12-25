package com.rideapp.support;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.order.OrderService;
import com.rideapp.rider.RiderLocationService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * M7 AI support: answers "where is my order?" and "why is it late?" by asking the
 * LLM to pick tools (get_order / get_rider_position), executing them against real
 * DB/Redis data, and turning the results into the final answer. The LLM never
 * invents a status — every answer is grounded in tool results. Without an LLM API
 * key a deterministic template is used instead. Admins additionally get a
 * delay-reason classification for ops.
 */
@Service
public class SupportService {

  private static final Logger log = LoggerFactory.getLogger(SupportService.class);

  private final OrderService orderService;
  private final RiderLocationService locationService;
  private final ObjectMapper objectMapper;
  // null when no LLM key is configured -> template mode.
  private final LlmClient llm;

  public SupportService(OrderService orderService, RiderLocationService locationService,
                        ObjectMapper objectMapper,
                        @Autowired(required = false) LlmClient llm,
                        @Value("${llm.api-key:}") String apiKey) {
    this.orderService = orderService;
    this.locationService = locationService;
    this.objectMapper = objectMapper;
    this.llm = (apiKey == null || apiKey.isBlank()) ? null : llm;
  }

  /** Why: answer one support question; ownership is enforced and answers are grounded in real order data. */
  public String ask(String userId, String role, String question, String orderId) {
    OrderService.OrderRow order = null;
    if (orderId != null && !orderId.isBlank()) {
      order = orderService.findById(orderId); // 404 if unknown
      boolean mayAsk = "ADMIN".equals(role)
          || order.customerId().equals(userId)
          || (order.restaurantId() != null && order.restaurantId().equals(userId))
          || (order.riderId() != null && order.riderId().equals(userId));
      if (!mayAsk) {
        throw new WebException(ErrorCode.FORBIDDEN,
            "you are not a participant of this order");
      }
    }

    Map<String, Object> riderPosition = null;
    boolean riderOnline = false;
    if (order != null && order.riderId() != null) {
      Point position = locationService.position(order.riderId());
      if (position != null) {
        riderPosition = Map.of("lat", position.getY(), "lng", position.getX());
      }
      riderOnline = locationService.isOnline(order.riderId());
    }

    String answer;
    if (llm == null) {
      answer = templateAnswer(question, order, riderPosition, riderOnline);
    } else {
      answer = llmAnswer(question, order, riderPosition, riderOnline);
      if (answer == null || answer.isBlank()) {
        answer = templateAnswer(question, order, riderPosition, riderOnline);
      }
    }

    if ("ADMIN".equals(role) && order != null) {
      String delay = delayReason(order, riderOnline);
      if (delay != null) {
        answer = answer + "\nDelay reason for ops: " + delay;
      }
    }
    return answer;
  }

  /** Why: LLM-driven answer with a two-turn tool loop; any failure falls back to the template. */
  private String llmAnswer(String question, OrderService.OrderRow order,
                           Map<String, Object> riderPosition, boolean riderOnline) {
    Map<String, Object> snapshot = snapshot(order, riderPosition, riderOnline);
    String system = """
        You are a support agent for a food delivery app. Answer using ONLY the
        tool results -- never invent a status, rider location, or ETA.
        Tools:
        - get_order(order_id): returns {id,status,customer_id,restaurant_id,rider_id,total,drop_lat,drop_lng}
        - get_rider_position(rider_id): returns {lat,lng} or null if unknown
        Preloaded snapshot: %s
        Reply with exactly one JSON object: {"tool":"get_order","args":{"order_id":"..."}}
        or {"tool":"get_rider_position","args":{"rider_id":"..."}}
        or {"answer":"<short plain-text answer>"}.""".formatted(objectMapper.valueToTree(snapshot));

    String user = "QUESTION: " + question;
    for (int round = 0; round < 3; round++) {
      String reply;
      try {
        reply = llm.chat(system, user);
      } catch (Exception e) {
        log.warn("LLM chat failed, using template answer", e);
        return null;
      }
      JsonNode node = safeParse(reply, objectMapper);
      String tool = node == null ? null : node.path("tool").asText(null);
      if (tool == null) {
        String answer = node == null ? null : node.path("answer").asText(null);
        return (answer == null || answer.isBlank()) ? null : answer;
      }
      JsonNode result = executeTool(tool, node.path("args"), order);
      user = "TOOL RESULT: " + result.toPrettyString()
          + "\n\nReply now with {\"answer\":\"...\"} only.";
    }
    return null; // give up after the tool loop -> caller uses the template
  }

  /** Why: execute one tool call against real DB/Redis data and return the result as JSON. */
  private JsonNode executeTool(String tool, JsonNode args, OrderService.OrderRow order) {
    try {
      switch (tool) {
        case "get_order":
          return objectMapper.valueToTree(snapshot(order, null, false));
        case "get_rider_position": {
          String riderId = args == null ? null : args.path("rider_id").asText(null);
          if (riderId == null || riderId.isBlank()) {
            riderId = order == null ? null : order.riderId();
          }
          Point position = riderId == null ? null : locationService.position(riderId);
          if (position == null) {
            return objectMapper.createObjectNode().put("rider_id", riderId).putNull("position");
          }
          return objectMapper.createObjectNode()
              .put("rider_id", riderId)
              .put("lat", position.getY())
              .put("lng", position.getX());
        }
        default:
          return objectMapper.createObjectNode().put("error", "unknown tool: " + tool);
      }
    } catch (Exception e) {
      log.warn("tool execution failed: {}", tool, e);
      return objectMapper.createObjectNode().put("error", "tool execution failed: " + tool);
    }
  }

  /** Why: deterministic, LLM-free answer built from the real order snapshot. */
  static String templateAnswer(String question, OrderService.OrderRow order,
                               Map<String, Object> riderPosition, boolean riderOnline) {
    if (order == null) {
      return "I can look up an order by order_id. Share the order id and I will tell you its status and the rider's last known location.";
    }
    StringBuilder out = new StringBuilder();
    out.append("Order ").append(order.id()).append(" is ").append(order.status().toLowerCase()).append(".");
    if (order.riderId() != null) {
      out.append(" Rider ").append(order.riderId());
      if (riderPosition != null) {
        out.append(" is at ").append(riderPosition.get("lat")).append(",").append(riderPosition.get("lng"));
      }
      if (!riderOnline) {
        out.append(" but appears offline");
      }
    }
    switch (order.status()) {
      case "DELIVERED" -> out.append(" It has been delivered.");
      case "CANCELLED" -> out.append(" It was cancelled.");
    }
    return out.toString();
  }

  /** Why: classifies why an order is late from real data (admin/ops only); null when there is no clear delay. */
  static String delayReason(OrderService.OrderRow order, boolean riderOnline) {
    String status = order.status();
    if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
      return null; // terminal: nothing to classify
    }
    if (order.riderId() == null) {
      return "unassigned";
    }
    if (!riderOnline) {
      return "rider_offline";
    }
    Instant updated = order.updatedAt();
    if (updated != null && Instant.now().isAfter(updated.plusSeconds(900))) {
      return "PICKED_UP".equals(status) ? "stalled_en_route" : "stalled_before_pickup";
    }
    return null; // no clear delay
  }

  /* ---------- helpers ---------- */

  private Map<String, Object> snapshot(OrderService.OrderRow order,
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

  @SuppressWarnings("unchecked")
  private static JsonNode safeParse(String reply, ObjectMapper mapper) {
    try {
      return mapper.readTree(reply);
    } catch (Exception e) {
      return null;
    }
  }
}
