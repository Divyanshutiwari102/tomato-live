package com.rideapp.auth;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;

/**
 * Returned by Spring Security when a protected call has no valid bearer token.
 * Emits the standard error envelope (401, TOKEN_INVALID) instead of a bare 401.
 */
@Component
public class JwtAuthEntryPoint implements AuthenticationEntryPoint {

  private final ObjectMapper objectMapper;

  public JwtAuthEntryPoint(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  @Override
  public void commence(HttpServletRequest request, HttpServletResponse response,
                       AuthenticationException authException) throws IOException, ServletException {
    write(response, HttpStatus.UNAUTHORIZED, ErrorCode.TOKEN_INVALID,
        "missing or invalid bearer token");
  }

  private void write(HttpServletResponse response, HttpStatus status, ErrorCode code,
                     String message) throws IOException {
    response.setStatus(status.value());
    response.setContentType("application/json");
    ErrorResponse body = new ErrorResponse(
        Instant.now(), status.value(),
        new ErrorResponse.ErrorBody(code.code(), message, "unknown"));
    objectMapper.writeValue(response.getOutputStream(), body);
  }
}
