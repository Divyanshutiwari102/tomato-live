package com.rideapp.health;

import com.rideapp.common.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * /health is always implemented and requires no authentication. Standalone
 * setup (no @WebMvcTest slice) keeps this fast and independent of the security
 * filter chain; role-based auth (401/403) is pinned in AuthEvalIntegrationTest
 * against the real filter chain.
 */
class HealthControllerTest {

  private MockMvc mockMvc;

  @BeforeEach
  void setup() {
    mockMvc = MockMvcBuilders.standaloneSetup(new HealthController())
        .setControllerAdvice(new GlobalExceptionHandler())
        .build();
  }

  @Test
  void healthReturnsUp() throws Exception {
    mockMvc.perform(get("/health"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("UP"));
  }
}
