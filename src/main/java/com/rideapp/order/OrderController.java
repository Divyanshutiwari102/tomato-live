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
 * Skeleton order controller (brief contract endpoints, not yet implemented).
 * create:  POST /api/orders with an Idempotency-Key header — inserts one
 *          orders row in PLACED state; rider assignment is dispatch's job and
 *          never runs inside this HTTP handler.
 * get:     GET /api/orders/{id} — returns id, status, total.
 * Cancel is not part of the brief contract and was removed here.
 */
@Tag(name = "order")
@RestController
@RequestMapping("/api/orders")
public class OrderController {

  public record CreateOrderRequest(String customerId, String pickup, String dropoff) {}

  public record OrderResponse(String id, String status, String total) {}

  @PostMapping
  public ResponseEntity<OrderResponse> create(@RequestBody CreateOrderRequest request) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "order creation is not implemented yet");
  }

  @GetMapping("/{id}")
  public ResponseEntity<OrderResponse> get(@PathVariable String id) {
    throw new WebException(ErrorCode.NOT_IMPLEMENTED, "order lookup is not implemented yet");
  }
}
