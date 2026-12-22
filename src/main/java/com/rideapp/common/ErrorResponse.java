package com.rideapp.common;

import java.time.Instant;

/**
 * Consistent JSON error envelope (documented in CLAUDE.md):
 *
 * {
 *   "timestamp": "...",
 *   "status": 400,
 *   "error": { "code": "...", "message": "...", "traceId": "..." }
 * }
 */
public record ErrorResponse(Instant timestamp, int status, ErrorBody error) {

  public record ErrorBody(String code, String message, String traceId) {}
}
