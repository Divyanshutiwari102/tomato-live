package com.rideapp.order;

import org.springframework.context.ApplicationEvent;

/**
 * Published by {@link OrderService} after the transaction commits when an
 * order's status changes. Tracking subscribers (SSE) are notified from this
 * event, so status updates only ever go out after the DB commit.
 */
public class OrderStatusChangedEvent extends ApplicationEvent {

  private final String orderId;
  private final String status;

  public OrderStatusChangedEvent(String orderId, String status) {
    super(orderId);
    this.orderId = orderId;
    this.status = status;
  }

  public String orderId() {
    return orderId;
  }

  public String status() {
    return status;
  }
}
