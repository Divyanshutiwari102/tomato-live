package com.rideapp.support;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.order.OrderService;
import com.rideapp.rider.RiderLocationService;
import com.rideapp.tracking.TrackingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.geo.Point;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
  private final TrackingService tracking;
  private final ObjectMapper objectMapper;
  // null when no LLM key is configured -> template mode.
  private final LlmClient llm;

  public SupportService(OrderService orderService, RiderLocationService locationService,
                        TrackingService tracking,
                        ObjectMapper objectMapper,
                        @Autowired(required = false) LlmClient llm,
                        @Value("${llm.api-key:}") String apiKey) {
    this.orderService = orderService;
    this.locationService = locationService;
    this.tracking = tracking;
    this.objectMapper = objectMapper;
    this.llm = (apiKey == null || apiKey.isBlank()) ? null : llm;
  }

  /** Why: answer one support question; ownership is enforced and answers are grounded in real order data.
   * When order_id is omitted, a customer is answered about their latest active order. */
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
    } else if ("CUSTOMER".equals(role)) {
      // No order named: answer about the customer's latest active order.
      order = orderService.findLatestActiveOrder(userId); // 404 if none
    } else {
      throw new WebException(ErrorCode.MISSING_PARAMETER, "order_id is required");
    }

    Map<String, Object> riderPosition = null;
    boolean riderOnline = false;
    if (order.riderId() != null) {
      Point position = locationService.position(order.riderId());
      if (position != null) {
        riderPosition = Map.of("lat", position.getY(), "lng", position.getX());
      }
      riderOnline = locationService.isOnline(order.riderId());
    }

    Double eta = tracking.etaSeconds(order);

    String answer;
    if (llm == null) {
      answer = templateAnswer(question, order, riderPosition, riderOnline, eta);
    } else {
      answer = llmAnswer(question, order, riderPosition, riderOnline);
      if (answer == null || answer.isBlank()) {
        answer = templateAnswer(question, order, riderPosition, riderOnline, eta);
      }
    }

    if (isLateQuestion(question) && order != null) {
      String delay = delayReason(order, riderOnline);
      if (delay != null) {
        answer = answer + "\nDelay reason" + ("ADMIN".equals(role) ? " for ops" : "") + ": " + delay;
      }
    }
    return answer;
  }

  /** Why: LLM-driven answer built on native function calling; any failure falls back to the template. */
  private String llmAnswer(String question, OrderService.OrderRow order,
                           Map<String, Object> riderPosition, boolean riderOnline) {
    Map<String, Object> snapshot = snapshot(order, riderPosition, riderOnline);
    String system = """
        You are a support agent for a food delivery app. Answer using ONLY the
        tool results -- never invent a status, rider location, or ETA.
        Call the native tools (get_order / get_rider_position) when you need
        real data. Preloaded order snapshot: %s
        When you have enough information, reply with a short plain-text answer.""".formatted(objectMapper.valueToTree(snapshot));

    String user = "QUESTION: " + question
        + (order == null ? "" : "\nORDER_ID: " + order.id());
    try {
      return llm.chat(system, user, order.id());
    } catch (Exception e) {
      log.warn("LLM chat failed, using template answer", e);
      return null;
    }
  }

  /** Why: deterministic, LLM-free answer built from the real order snapshot. */
  static String templateAnswer(String question, OrderService.OrderRow order,
                               Map<String, Object> riderPosition, boolean riderOnline, Double etaSeconds) {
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
    if (etaSeconds != null) {
      out.append(" ETA about ").append(Math.round(etaSeconds)).append(" seconds.");
    }
    switch (order.status()) {
      case "DELIVERED" -> out.append(" It has been delivered.");
      case "CANCELLED" -> out.append(" It was cancelled.");
    }
    return out.toString();
  }

  /** Why: true when the question asks why the order is late -- answered from real data instead of the LLM. */
  private static boolean isLateQuestion(String question) {
    return question != null && question.toLowerCase(Locale.ROOT).contains("late");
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

  /** Why: active orders with a delay reason, for the admin ops view. */
  public List<Delay> delays() {
    List<Delay> out = new ArrayList<>();
    for (OrderService.OrderRow order : orderService.activeOrders()) {
      String riderId = order.riderId();
      Point position = riderId == null ? null : locationService.position(riderId);
      boolean riderOnline = riderId != null && locationService.isOnline(riderId);
      String delay = delayReason(order, riderOnline);
      if (delay == null) {
        continue; // no clear delay from real data
      }
      Double eta = tracking.etaSeconds(order);
      out.add(new Delay(order.id(), order.status(), riderId, delay, eta,
          position == null ? null : position.getY(),
          position == null ? null : position.getX()));
    }
    return out;
  }

  public record Delay(String order_id, String status, String rider_id, String delay_reason,
                      Double eta_seconds, Double rider_lat, Double rider_lng) {}

}
