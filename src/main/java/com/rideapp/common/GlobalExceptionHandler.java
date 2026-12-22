package com.rideapp.common;

import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;

/**
 * Single place that turns exceptions into the standard error envelope, so every
 * endpoint (skeleton or real) answers with the same shape and an X-Trace-Id.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

  @ExceptionHandler(WebException.class)
  public ResponseEntity<ErrorResponse> handle(WebException ex, HttpServletRequest request) {
    return build(ex.code(), ex.code().status().value(), ex.getMessage(), request);
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<ErrorResponse> handle(MethodArgumentNotValidException ex,
                                              HttpServletRequest request) {
    String message = ex.getBindingResult().getFieldErrors().stream()
        .map(error -> error.getField() + " " + error.getDefaultMessage())
        .findFirst()
        .orElse("invalid request");
    return build(ErrorCode.VALIDATION_FAILED, 400, message, request);
  }

  @ExceptionHandler(MissingServletRequestParameterException.class)
  public ResponseEntity<ErrorResponse> handle(MissingServletRequestParameterException ex,
                                              HttpServletRequest request) {
    return build(ErrorCode.MISSING_PARAMETER, 400,
        "missing parameter: " + ex.getParameterName(), request);
  }

  @ExceptionHandler(NoHandlerFoundException.class)
  public ResponseEntity<ErrorResponse> handle(NoHandlerFoundException ex,
                                              HttpServletRequest request) {
    return build(ErrorCode.RESOURCE_NOT_FOUND, 404,
        "no handler for " + ex.getRequestURL(), request);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ErrorResponse> handle(Exception ex, HttpServletRequest request) {
    return build(ErrorCode.INTERNAL_ERROR, 500,
        "unexpected error: " + sanitize(ex.getMessage()), request);
  }

  private ResponseEntity<ErrorResponse> build(ErrorCode code, int status,
                                              String message, HttpServletRequest request) {
    ErrorResponse response = new ErrorResponse(
        Instant.now(),
        status,
        new ErrorResponse.ErrorBody(code.code(), message, traceId(request)));
    return ResponseEntity.status(status)
        .header("X-Trace-Id", response.error().traceId())
        .body(response);
  }

  private String traceId(HttpServletRequest request) {
    String traceId = MDC.get("traceId");
    return (traceId == null || traceId.isBlank()) ? "unknown" : traceId;
  }

  /** Never leak exception internals (stack traces, SQL) to the client. */
  private String sanitize(String message) {
    return message == null ? "unexpected error" : message;
  }
}
