package com.rideapp.auth;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.ErrorResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Instant;

/**
 * Returned by Spring Security when an authenticated caller lacks the required
 * role (e.g. customer on an admin-only endpoint). Emits the standard envelope
 * (403, FORBIDDEN).
 */
@Component
public class JwtAccessDeniedHandler implements AccessDeniedHandler {

  private final ObjectMapper objectMapper;

  public JwtAccessDeniedHandler(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  @Override
  public void handle(HttpServletRequest request, HttpServletResponse response,
                     AccessDeniedException accessDeniedException)
      throws IOException, ServletException {
    write(response, HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "insufficient role");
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
