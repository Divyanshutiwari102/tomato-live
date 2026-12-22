package com.rideapp.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Security scaffold. JWT auth with the four brief roles
 * (customer, restaurant, rider, admin) is a deferred feature — M1 is listed in
 * CLAUDE.md but not implemented in this phase — so every request is permitted
 * for now and endpoints return 501 NOT_IMPLEMENTED until their feature lands.
 *
 * The "accept any bearer token" skeleton filter
 * (config.BearerTokenAuthenticationFilter) and the test-only
 * TestAuthFilter were deleted per the brief; real jjwt verification is wired
 * here during the auth feature.
 */
@Configuration
public class SecurityConfig {

  @Bean
  public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
    http.csrf(csrf -> csrf.disable())
        .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
    return http.build();
  }
}
