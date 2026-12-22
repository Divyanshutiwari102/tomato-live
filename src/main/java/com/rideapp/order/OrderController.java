package com.rideapp.order;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.swagger.v3.oas.annotations.tags.Tag;

/**
 * Skeleton order controller. The real create path inserts one
 * {@code orders} row with status CREATED (the dispatcher assigns a rider
 * off-request — see DESIGN §3). Cancel is a conditional UPDATE so an order is
 * never cancelled twice.
 */
@Tag(name = "order")
@RestController
@RequestMapping("/api/orders")
public class OrderController {

  public record CreateOrderRequest(String customerId, String pickup, String dropoff) {}

  public record OrderResponse(String id, String status, String riderId) {}

  @PostMapping
  public ResponseEntity<OrderResponse> create(@RequestBody CreateOrderRequest request) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "order creation is not implemented yet");
  }

  @GetMapping("/{id}")
  public ResponseEntity<OrderResponse> get(@PathVariable String id) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "order lookup is not implemented yet");
  }

  @PostMapping("/{id}/cancel")
  public ResponseEntity<Void> cancel(@PathVariable String id) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "order cancellation is not implemented yet");
  }
}
