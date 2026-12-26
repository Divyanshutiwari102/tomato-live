package com.rideapp.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.auth.AuthController.RegisterRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rate limiting (M7-adjacent): login, register and support/ask are protected by
 * a Redis fixed-window counter; 429 answers use the standard error envelope.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
    "eval.hooks-enabled=true",
    "rate.limit.requests-per-window=2",
    "ADMIN_EMAIL=admin@example.com",
    "ADMIN_PASSWORD=Str0ngAdmin!",
})
class RateLimitingIntegrationTest {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15");

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("jwt.ttl-seconds", () -> "86400");
  }

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private StringRedisTemplate redis;

  @BeforeEach
  void clearRateLimitKeys() {
    Set<String> keys = redis.keys("ratelimit:*");
    if (keys != null && !keys.isEmpty()) {
      redis.delete(keys);
    }
  }

  @Test
  void registerIsRateLimitedWithStandardErrorEnvelope() throws Exception {
    // Two registrations are fine; the third is rate limited (same client IP).
    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(
                new RegisterRequest("rate-limit-1@example.com", "pass123", "customer"))))
        .andExpect(status().is2xxSuccessful());
    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(
                new RegisterRequest("rate-limit-2@example.com", "pass123", "customer"))))
        .andExpect(status().is2xxSuccessful());

    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(
                new RegisterRequest("rate-limit-3@example.com", "pass123", "customer"))))
        .andExpect(status().isTooManyRequests())
        .andExpect(jsonPath("$.status").value(429))
        .andExpect(jsonPath("$.error.code").value("RATE_LIMITED"))
        .andExpect(jsonPath("$.error.message").value("rate limit exceeded; try again later"))
        .andExpect(header().exists("X-Trace-Id"))
        .andExpect(header().exists("Retry-After"));
  }

  @Test
  void unprotectedPathsAreNotRateLimited() throws Exception {
    for (int i = 0; i < 5; i++) {
      mockMvc.perform(get("/health")).andExpect(status().isOk());
    }
  }

}
