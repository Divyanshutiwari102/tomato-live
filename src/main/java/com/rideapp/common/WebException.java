package com.rideapp.common;

/**
 * Business/validation exception carrying an {@link ErrorCode}. Controllers
 * throw this; {@link GlobalExceptionHandler} turns it into the standard JSON
 * error envelope. Never an in-memory lock or flow control — just errors.
 */
public class WebException extends RuntimeException {

  private final ErrorCode code;

  public WebException(ErrorCode code, String message) {
    super(message);
    this.code = code;
  }

  public ErrorCode code() {
    return code;
  }
}
