package com.rideapp.config;

import java.util.Optional;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import com.rideapp.common.TraceIdFilter;
import com.rideapp.test.TestAuthFilter;

/**
 * Security skeleton: stateless sessions, CSRF disabled (stateless API).
 * /health, /docs, OpenAPI and /api/test are public; everything else requires
 * an authenticated Bearer token handled by BearerTokenAuthenticationFilter.
 * Real JWT verification is wired into that filter during the auth feature.
 */
@Configuration
public class SecurityConfig {

  @Bean
  public SecurityFilterChain filterChain(HttpSecurity http,
                                         BearerTokenAuthenticationFilter bearerFilter,
                                         Optional<TestAuthFilter> testAuthFilter)
      throws Exception {
    http.csrf(csrf -> csrf.disable())
        .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth
            .requestMatchers("/health", "/error", "/docs**", "/v3/api-docs/**",
                             "/swagger-ui/**", "/swagger-ui.html", "/api/test/**")
            .permitAll()
            .anyRequest().authenticated());
    http.addFilterBefore(bearerFilter, UsernamePasswordAuthenticationFilter.class);
    testAuthFilter.ifPresent(f ->
        http.addFilterBefore(f, BearerTokenAuthenticationFilter.class));
    return http.build();
  }

  @Bean
  public BearerTokenAuthenticationFilter bearerTokenAuthenticationFilter(ObjectMapper objectMapper) {
    return new BearerTokenAuthenticationFilter(objectMapper);
  }

  @Bean
  public TraceIdFilter traceIdFilter() {
    return new TraceIdFilter();
  }
}
