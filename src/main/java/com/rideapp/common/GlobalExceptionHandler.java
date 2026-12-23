package com.rideapp.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.security.access.AccessDeniedException;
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

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  @ExceptionHandler(WebException.class)
  public ResponseEntity<ErrorResponse> handle(WebException ex, HttpServletRequest request) {
    return build(ex.code(), ex.code().status().value(), ex.getMessage(), request);
  }

  @ExceptionHandler(AccessDeniedException.class)
  public ResponseEntity<ErrorResponse> handle(AccessDeniedException ex,
                                              HttpServletRequest request) {
    // Method-security denials (@PreAuthorize) escape the filter chain; map them
    // to the same 403 envelope the access-denied handler writes for filter-level denials.
    return build(ErrorCode.FORBIDDEN, 403, "access denied", request);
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

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ErrorResponse> handle(HttpMessageNotReadableException ex,
                                              HttpServletRequest request) {
    return build(ErrorCode.VALIDATION_FAILED, 400,
        "malformed JSON request: " + firstMessage(ex), request);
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
    log.error("unexpected error", ex);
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

  private String firstMessage(HttpMessageNotReadableException ex) {
    String msg = ex.getMessage();
    return msg == null ? "malformed JSON" : msg;
  }
}
