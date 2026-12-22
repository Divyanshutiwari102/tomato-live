package com.rideapp.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Every request gets a trace id (from X-Trace-Id header, or generated).
 * It is put in MDC (so logs carry it) and echoed in the response header, so
 * the client can correlate a call with server-side logs.
 */
@Component
public class TraceIdFilter extends OncePerRequestFilter {

  public static final String TRACE_HEADER = "X-Trace-Id";

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request,
                                  @NonNull HttpServletResponse response,
                                  @NonNull FilterChain chain)
      throws ServletException, IOException {
    String traceId = request.getHeader(TRACE_HEADER);
    if (traceId == null || traceId.isBlank()) {
      traceId = java.util.UUID.randomUUID().toString();
    }
    MDC.put("traceId", traceId);
    response.setHeader(TRACE_HEADER, traceId);
    try {
      chain.doFilter(request, response);
    } finally {
      MDC.remove("traceId");
    }
  }
}
