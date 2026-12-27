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
 *
 * All three answer paths (prompt, LLM tools, template) are built from the same
 * OrderSnapshot — one real snapshot of status, rider_assigned, rider_online,
 * position, eta_seconds and delay_reason computed from live DB/Redis data.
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

    // One real snapshot from live DB/Redis data — feeds the prompt, the LLM
    // tools and the template identically, so none of them can stray from it.
    OrderSnapshot snapshot = buildSnapshot(order);

    String answer;
    if (llm == null) {
      answer = templateAnswer(question, snapshot);
    } else {
      answer = llmAnswer(question, order.id(), snapshot);
      if (answer == null || answer.isBlank()) {
        answer = templateAnswer(question, snapshot);
      }
    }

    if (isLateQuestion(question)) {
      String delay = snapshot.delay_reason();
      if (delay != null) {
        answer = answer + "\nDelay reason" + ("ADMIN".equals(role) ? " for ops" : "") + ": " + delay;
      }
    }
    return answer;
  }

  /** Why: LLM-driven answer built on native function calling; any failure falls back to the template. */
  private String llmAnswer(String question, String orderId, OrderSnapshot snapshot) {
    String system = """
        You are a support agent for a food delivery app. Answer using ONLY the
        tool results and the preloaded order snapshot -- never invent a status,
        rider location, or ETA. Call the native tools (get_order /
        get_rider_position) when you need real data.

        Preloaded order snapshot: %s

        Delay guidance: the snapshot includes delay_reason. It is null when
        real data shows no clear delay. If delay_reason is null, say that no
        specific delay is detected and never guess a reason or invent an ETA.

        When you have enough information, reply with a short plain-text answer.""".formatted(objectMapper.valueToTree(snapshot));

    String user = "QUESTION: " + question + (orderId == null ? "" : "\nORDER_ID: " + orderId);
    try {
      return llm.chat(system, user, snapshot);
    } catch (Exception e) {
      log.warn("LLM chat failed, using template answer", e);
      return null;
    }
  }

  /** Why: deterministic, LLM-free answer built from the real order snapshot. */
  static String templateAnswer(String question, OrderSnapshot snapshot) {
    if (snapshot == null || snapshot.order_id() == null) {
      return "I can look up an order by order_id. Share the order id and I will tell you its status and the rider's last known location.";
    }
    StringBuilder out = new StringBuilder();
    out.append("Order ").append(snapshot.order_id()).append(" is ").append(snapshot.status().toLowerCase()).append(".");
    if (snapshot.rider_assigned() != null) {
      out.append(" Rider ").append(snapshot.rider_assigned());
      if (snapshot.position() != null) {
        out.append(" is at ").append(snapshot.position().get("lat")).append(",").append(snapshot.position().get("lng"));
      }
      if (!snapshot.rider_online()) {
        out.append(" but appears offline");
      }
    }
    Double eta = snapshot.eta_seconds();
    if (eta != null && eta > 0) {
      out.append(" ETA about ").append(Math.round(eta)).append(" seconds.");
    }
    switch (snapshot.status()) {
      case "DELIVERED" -> out.append(" It has been delivered.");
      case "CANCELLED" -> out.append(" It was cancelled.");
    }
    return out.toString();
  }

  /** Why: builds the one real snapshot fed to the prompt, the tools and the template. */
  private OrderSnapshot buildSnapshot(OrderService.OrderRow order) {
    String riderId = order.riderId();
    Map<String, Object> position = null;
    boolean riderOnline = false;
    if (riderId != null) {
      Point point = locationService.position(riderId);
      if (point != null) {
        position = Map.of("lat", point.getY(), "lng", point.getX());
      }
      riderOnline = locationService.isOnline(riderId);
    }
    return new OrderSnapshot(
        order.id(), order.status(), riderId, riderOnline, position,
        tracking.etaSeconds(order), delayReason(order, riderOnline));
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

  /** Why: active orders with a delay reason, for the admin ops view — same snapshot build as the ask path. */
  public List<Delay> delays() {
    List<Delay> out = new ArrayList<>();
    for (OrderService.OrderRow order : orderService.activeOrders()) {
      OrderSnapshot snapshot = buildSnapshot(order);
      String delay = snapshot.delay_reason();
      if (delay == null) {
        continue; // no clear delay from real data
      }
      Double riderLat = null;
      Double riderLng = null;
      if (snapshot.position() != null) {
        riderLat = (Double) snapshot.position().get("lat");
        riderLng = (Double) snapshot.position().get("lng");
      }
      out.add(new Delay(order.id(), order.status(), snapshot.rider_assigned(), delay,
          snapshot.eta_seconds(), riderLat, riderLng));
    }
    return out;
  }

  public record Delay(String order_id, String status, String rider_id, String delay_reason,
                      Double eta_seconds, Double rider_lat, Double rider_lng) {}

}
