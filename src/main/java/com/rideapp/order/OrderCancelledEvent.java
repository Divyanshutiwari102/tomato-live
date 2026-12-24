package com.rideapp.order;

/**
 * Published by {@link OrderService} within the same transaction when an order
 * is cancelled, before commit. {@link com.rideapp.dispatch.DispatchService}
 * listens (with {@code beforeCommit = true}) and expires any pending offer for
 * the order so the rider's capacity is freed atomically with the cancellation.
 * Using an event breaks the circular constructor dependency (OrderService does
 * not depend on DispatchService).
 */
public class OrderCancelledEvent {
  private final String orderId;

  public OrderCancelledEvent(String orderId) {
    this.orderId = orderId;
  }

  public String getOrderId() {
    return orderId;
  }
}
