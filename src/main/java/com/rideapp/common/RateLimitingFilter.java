package com.rideapp.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Redis fixed-window rate limiter for abuse-prone paths only
 * (auth register/login and support ask). Every other endpoint is untouched.
 * Fail-open: if Redis is unreachable the request goes through. Limits are
 * generous and configurable per path window.
 */
@Component
@ConditionalOnProperty(name = "rate.limit.enabled", havingValue = "true", matchIfMissing = true)
public class RateLimitingFilter extends OncePerRequestFilter {

  private static final Logger log = LoggerFactory.getLogger(RateLimitingFilter.class);
  private static final String KEY_PREFIX = "ratelimit";
  private static final String MESSAGE = "rate limit exceeded; try again later";

  private final StringRedisTemplate redis;
  private final ObjectMapper objectMapper;
  private final Set<String> protectedPaths;
  private final int requestsPerWindow;
  private final int windowSeconds;

  public RateLimitingFilter(StringRedisTemplate redis, ObjectMapper objectMapper,
      @Value("${rate.limit.requests-per-window:60}") int requestsPerWindow,
      @Value("${rate.limit.window-seconds:60}") int windowSeconds,
      @Value("${rate.limit.paths:/api/auth/register,/api/auth/login,/api/support/ask}") String paths) {
    this.redis = redis;
    this.objectMapper = objectMapper;
    this.requestsPerWindow = requestsPerWindow;
    this.windowSeconds = windowSeconds;
    Set<String> parsed = new LinkedHashSet<>();
    for (String p : paths.split(",")) {
      p = p.trim();
      if (!p.isEmpty()) {
        parsed.add(p);
      }
    }
    this.protectedPaths = parsed;
  }

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request,
                                  @NonNull HttpServletResponse response,
                                  @NonNull FilterChain chain)
      throws ServletException, IOException {
    String uri = request.getRequestURI();
    if (!protectedPaths.contains(uri)) {
      chain.doFilter(request, response);
      return;
    }

    String clientId = request.getRemoteAddr();
    if (clientId == null || clientId.isBlank()) {
      clientId = "unknown";
    }
    String key = KEY_PREFIX + ":" + uri + ":" + clientId;

    Long count;
    try {
      count = redis.opsForValue().increment(key);
      if (count == null) {
        // Redis unreachable: fail open.
        chain.doFilter(request, response);
        return;
      }
      if (count == 1) {
        redis.expire(key, windowSeconds, TimeUnit.SECONDS);
      }
    } catch (Exception e) {
      log.warn("rate limit check failed for {}, allowing request", uri, e);
      chain.doFilter(request, response);
      return;
    }

    if (count > requestsPerWindow) {
      deny(response, request);
      return;
    }
    chain.doFilter(request, response);
  }

  private void deny(HttpServletResponse response, HttpServletRequest request) throws IOException {
    String traceId = request.getHeader("X-Trace-Id");
    if (traceId == null || traceId.isBlank()) {
      traceId = java.util.UUID.randomUUID().toString();
    }
    response.setHeader("X-Trace-Id", traceId);
    response.setHeader("Retry-After", String.valueOf(windowSeconds));
    response.setStatus(429);
    response.setContentType("application/json");
    ErrorResponse error = new ErrorResponse(Instant.now(), 429,
        new ErrorResponse.ErrorBody(ErrorCode.RATE_LIMITED.code(), MESSAGE, traceId));
    objectMapper.writeValue(response.getWriter(), error);
  }
}
