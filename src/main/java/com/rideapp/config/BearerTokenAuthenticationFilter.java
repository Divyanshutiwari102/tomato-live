package com.rideapp.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.common.ErrorCode;
import com.rideapp.common.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Skeleton Bearer-token filter. It accepts any "Bearer <token>" header and
 * establishes a skeleton authentication so secured endpoints compile against a
 * real filter chain. Replace the "accept any token" block with jjwt
 * validation (see auth.JwtService) during the auth feature.
 *
 * This filter never touches the database or Redis — it is pure request-time
 * auth, which is allowed off the dispatch path because dispatch itself is
 * never inside an HTTP request.
 */
public class BearerTokenAuthenticationFilter extends OncePerRequestFilter {

  private final ObjectMapper objectMapper;

  BearerTokenAuthenticationFilter(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  @Override
  protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
    String path = request.getRequestURI().substring(request.getContextPath().length());
    return path.equals("/health")
        || path.equals("/error")
        || path.startsWith("/docs")
        || path.equals("/v3/api-docs")
        || path.startsWith("/v3/api-docs/")
        || path.equals("/swagger-ui.html")
        || path.startsWith("/swagger-ui/")
        || path.equals("/api/test")
        || path.startsWith("/api/test/");
  }

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request,
                                  @NonNull HttpServletResponse response,
                                  @NonNull FilterChain chain)
      throws ServletException, IOException {
    var context = SecurityContextHolder.getContext();
    if (context.getAuthentication() != null && context.getAuthentication().isAuthenticated()) {
      // TestAuthFilter already authenticated this request (test profile).
      chain.doFilter(request, response);
      return;
    }
    String auth = request.getHeader("Authorization");
    if (auth == null || !auth.startsWith("Bearer ")) {
      writeError(response, 401, ErrorCode.TOKEN_INVALID, "missing bearer token");
      return;
    }
    // Skeleton: accept any bearer token. Auth feature replaces this block.
    context.setAuthentication(
        new UsernamePasswordAuthenticationToken("skeleton-user", null, List.of()));
    chain.doFilter(request, response);
  }

  private void writeError(HttpServletResponse response, int status, ErrorCode code,
                          String message) throws IOException {
    response.setStatus(status);
    response.setContentType("application/json");
    ErrorResponse body = new ErrorResponse(
        java.time.Instant.now(), status,
        new ErrorResponse.ErrorBody(code.code(), message, "unknown"));
    objectMapper.writeValue(response.getOutputStream(), body);
  }
}
