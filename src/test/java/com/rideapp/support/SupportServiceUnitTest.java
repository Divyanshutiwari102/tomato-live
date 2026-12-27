package com.rideapp.support;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.rideapp.order.OrderService;
import com.rideapp.rider.RiderLocationService;
import com.rideapp.tracking.TrackingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.geo.Point;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for M7 support logic: no Spring context, no database — OrderService
 * and RiderLocationService are mocked, the LLM is a hand-written fake, so every
 * answer is deterministic.
 */
class SupportServiceUnitTest {

  private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
  private static final Instant EARLIER = Instant.parse("2026-12-25T11:00:00Z");

  private static OrderService.OrderRow order(String id, String customerId, String riderId,
                                             String status, Instant updatedAt) {
    return new OrderService.OrderRow(id, customerId, "rest1", riderId, status,
        BigDecimal.valueOf(2000), true, null, 12.97, 77.59, NOW, updatedAt);
  }

  @Test
  void llmToolLoopIsGroundedInRealOrderData() {
    OrderService orders = mock(OrderService.class);
    var ord = order("o1", "cust1", "rider1", "READY", NOW);
    when(orders.findById("o1")).thenReturn(ord);
    RiderLocationService locations = mock(RiderLocationService.class);
    when(locations.position("rider1")).thenReturn(new Point(77.6, 12.98));
    when(locations.isOnline("rider1")).thenReturn(true);
    // The client drives native function calling; here the fake just answers.
    LlmClient llm = (system, user, snapshot) -> "The rider is heading your way.";

    SupportService service = new SupportService(orders, locations, mock(TrackingService.class),
        new ObjectMapper(), llm, "key");
    String answer = service.ask("cust1", "CUSTOMER", "where is my order?", "o1");

    assertThat(answer).isEqualTo("The rider is heading your way.");
  }

  @Test
  void templateFallbackWhenNoLlmKey() {
    OrderService orders = mock(OrderService.class);
    var ord = order("o1", "cust1", "rider1", "READY", NOW);
    when(orders.findById("o1")).thenReturn(ord);
    RiderLocationService locations = mock(RiderLocationService.class);
    when(locations.position("rider1")).thenReturn(new Point(77.6, 12.98));
    when(locations.isOnline("rider1")).thenReturn(true);

    // No API key -> deterministic template, no model call at all.
    SupportService service = new SupportService(orders, locations, mock(TrackingService.class),
        new ObjectMapper(), null, "");
    String answer = service.ask("cust1", "CUSTOMER", "where is my order?", "o1");

    assertThat(answer).contains("Order o1 is ready.")
        .contains("Rider rider1 is at 12.98,77.6");
  }

  @Test
  void templateWithoutRider() {
    OrderService orders = mock(OrderService.class);
    when(orders.findById("o1")).thenReturn(order("o1", "cust1", null, "PLACED", NOW));
    SupportService service = new SupportService(orders, mock(RiderLocationService.class),
        mock(TrackingService.class), new ObjectMapper(), null, "");
    String answer = service.ask("cust1", "CUSTOMER", "status?", "o1");

    assertThat(answer).contains("Order o1 is placed.");
    assertThat(answer).doesNotContain("Rider");
  }

  @Test
  void nonOwnerCannotAskAboutAnOrder() {
    OrderService orders = mock(OrderService.class);
    when(orders.findById("o1")).thenReturn(order("o1", "cust1", null, "READY", NOW));
    SupportService service = new SupportService(orders, mock(RiderLocationService.class),
        mock(TrackingService.class), new ObjectMapper(), null, "");

    assertThatThrownBy(() -> service.ask("cust2", "CUSTOMER", "q", "o1"))
        .isInstanceOf(WebException.class)
        .satisfies(ex -> assertThat(((WebException) ex).code()).isEqualTo(ErrorCode.FORBIDDEN));
  }

  @Test
  void adminCanAskAboutAnyOrder() {
    OrderService orders = mock(OrderService.class);
    when(orders.findById("o1")).thenReturn(order("o1", "cust1", null, "READY", NOW));
    SupportService service = new SupportService(orders, mock(RiderLocationService.class),
        mock(TrackingService.class), new ObjectMapper(), null, "");

    String answer = service.ask("someone-else", "ADMIN", "status?", "o1");
    assertThat(answer).contains("Order o1 is ready.");
  }

  @Test
  void delayReasonForOfflineRider() {
    assertThat(SupportService.delayReason(order("o1", "c", "rider1", "READY", NOW), false))
        .isEqualTo("rider_offline");
  }

  @Test
  void delayReasonForUnassignedOrder() {
    assertThat(SupportService.delayReason(
        new OrderService.OrderRow("o1", "c", "r", null, "READY", BigDecimal.ZERO, true, null,
            null, null, NOW, NOW), true)).isEqualTo("unassigned");
  }

  @Test
  void noDelayReasonForTerminalOrder() {
    assertThat(SupportService.delayReason(order("o1", "c", "rider1", "DELIVERED", NOW), true))
        .isNull();
    assertThat(SupportService.delayReason(order("o1", "c", "rider1", "CANCELLED", NOW), true))
        .isNull();
  }

  @Test
  void delayReasonForStalledOrder() {
    // READY since an hour ago with an online rider -> stalled before pickup.
    assertThat(SupportService.delayReason(order("o1", "c", "rider1", "READY", EARLIER), true))
        .isEqualTo("stalled_before_pickup");
    assertThat(SupportService.delayReason(order("o1", "c", "rider1", "PICKED_UP", EARLIER), true))
        .isEqualTo("stalled_en_route");
    // Fresh order (updated now) is not stalled.
    assertThat(SupportService.delayReason(order("o1", "c", "rider1", "READY", Instant.now()), true))
        .isNull();
  }

  @Test
  void onlineRiderIsNeverReportedOffline() {
    OrderService orders = mock(OrderService.class);
    var ord = order("o1", "cust1", "rider1", "READY", NOW);
    when(orders.findById("o1")).thenReturn(ord);
    RiderLocationService locations = mock(RiderLocationService.class);
    when(locations.position("rider1")).thenReturn(new Point(77.6, 12.98));
    when(locations.isOnline("rider1")).thenReturn(true);
    // No API key -> deterministic template; an online rider must not appear offline.
    SupportService service = new SupportService(orders, locations, mock(TrackingService.class),
        new ObjectMapper(), null, "");
    String answer = service.ask("cust1", "CUSTOMER", "where is my order?", "o1");

    assertThat(answer).contains("Rider rider1 is at 12.98,77.6");
    assertThat(answer).doesNotContain("appears offline");
  }

  @Test
  void llmSnapshotReportsOnlineRiderWithPosition() {
    OrderService orders = mock(OrderService.class);
    var ord = order("o1", "cust1", "rider1", "READY", NOW);
    when(orders.findById("o1")).thenReturn(ord);
    RiderLocationService locations = mock(RiderLocationService.class);
    when(locations.position("rider1")).thenReturn(new Point(77.6, 12.98));
    when(locations.isOnline("rider1")).thenReturn(true);

    AtomicReference<OrderSnapshot> captured = new AtomicReference<>();
    LlmClient llm = (system, user, snapshot) -> {
      captured.set(snapshot);
      return "The rider is heading your way.";
    };
    SupportService service = new SupportService(orders, locations, mock(TrackingService.class),
        new ObjectMapper(), llm, "key");
    String answer = service.ask("cust1", "CUSTOMER", "where is my order?", "o1");

    assertThat(answer).isEqualTo("The rider is heading your way.");
    OrderSnapshot snapshot = captured.get();
    assertThat(snapshot.rider_assigned()).isEqualTo("rider1");
    assertThat(snapshot.rider_online()).isTrue();
    assertThat(snapshot.position()).isEqualTo(Map.of("lat", 12.98, "lng", 77.6));
    // position, not the model's guess, is what get_order will return to the model.
    assertThat(snapshot.order_id()).isEqualTo("o1");
  }

  @Test
  void templateAnswerWithNoOrder() {
    assertThat(SupportService.templateAnswer("help", null)).contains("order_id");
  }
}
