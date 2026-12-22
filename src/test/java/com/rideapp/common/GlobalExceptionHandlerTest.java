package com.rideapp.common;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit test for the single error contract: every exception becomes the same
 * JSON envelope with code, message, trace id and matching HTTP status.
 */
class GlobalExceptionHandlerTest {

  @Test
  void webExceptionMapsToStandardEnvelope() {
    GlobalExceptionHandler handler = new GlobalExceptionHandler();
    MockHttpServletRequest request = new MockHttpServletRequest();

    ResponseEntity<ErrorResponse> result =
        handler.handle(new WebException(ErrorCode.RIDER_CAPACITY_EXCEEDED, "rider is full"), request);

    assertThat(result.getStatusCode().value()).isEqualTo(409);
    ErrorResponse body = java.util.Objects.requireNonNull(result.getBody());
    assertThat(body.error().code()).isEqualTo("RIDER_CAPACITY_EXCEEDED");
    assertThat(body.error().message()).isEqualTo("rider is full");
    assertThat(body.error().traceId()).isNotBlank();
    assertThat(result.getHeaders().getFirst("X-Trace-Id")).isEqualTo(body.error().traceId());
  }
}
