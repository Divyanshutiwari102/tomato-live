package com.rideapp.common;

import org.springframework.http.HttpStatus;

/**
 * Machine-readable error codes shared by controllers and the global handler.
 * One place to change a code or its HTTP status.
 */
public enum ErrorCode {
  VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED"),
  MISSING_PARAMETER(HttpStatus.BAD_REQUEST, "MISSING_PARAMETER"),
  RESOURCE_NOT_FOUND(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND"),
  INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS"),
  TOKEN_INVALID(HttpStatus.UNAUTHORIZED, "TOKEN_INVALID"),
  FORBIDDEN(HttpStatus.FORBIDDEN, "FORBIDDEN"),
  ORDER_ALREADY_ASSIGNED(HttpStatus.CONFLICT, "ORDER_ALREADY_ASSIGNED"),
  RIDER_CAPACITY_EXCEEDED(HttpStatus.CONFLICT, "RIDER_CAPACITY_EXCEEDED"),
  OFFER_EXPIRED(HttpStatus.CONFLICT, "OFFER_EXPIRED"),
  LATE_ACCEPT(HttpStatus.CONFLICT, "LATE_ACCEPT"),
  RATE_LIMITED(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED"),
  INVALID_TRANSITION(HttpStatus.CONFLICT, "INVALID_TRANSITION"),
  IDEMPOTENCY_CONFLICT(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT"),
  NOT_IMPLEMENTED(HttpStatus.NOT_IMPLEMENTED, "NOT_IMPLEMENTED"),
  INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR");

  private final HttpStatus status;
  private final String code;

  ErrorCode(HttpStatus status, String code) {
    this.status = status;
    this.code = code;
  }

  public HttpStatus status() {
    return status;
  }

  public String code() {
    return code;
  }
}
