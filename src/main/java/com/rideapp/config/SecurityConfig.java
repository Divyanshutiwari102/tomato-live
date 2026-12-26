package com.rideapp.config;

import com.rideapp.auth.JwtAccessDeniedHandler;
import com.rideapp.auth.JwtAuthEntryPoint;
import com.rideapp.auth.JwtAuthenticationFilter;
import com.rideapp.common.RateLimitingFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import jakarta.servlet.DispatcherType;
import org.springframework.security.web.util.matcher.DispatcherTypeRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatchers;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;

/**
 * M1 security: stateless JWT auth. Auth/register/login/eval and docs are public;
 * every other endpoint requires a valid bearer token. Role authorities come
 * from the JWT (ROLE_CUSTOMER / ROLE_RESTAURANT / ROLE_RIDER / ROLE_ADMIN).
 */
@Configuration
@EnableMethodSecurity(prePostEnabled = true)
public class SecurityConfig {

  @Bean
  public SecurityFilterChain filterChain(HttpSecurity http,
                                         JwtAuthenticationFilter jwtFilter,
                                         RateLimitingFilter rateLimitingFilter,
                                         JwtAuthEntryPoint entryPoint,
                                         JwtAccessDeniedHandler accessDeniedHandler)
      throws Exception {
    http.csrf(csrf -> csrf.disable())
        .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth
            .requestMatchers(HttpMethod.POST, "/api/auth/register", "/api/auth/login").permitAll()
            // The webhook is public — it is authenticated by its HMAC signature, not a bearer token.
            .requestMatchers(HttpMethod.POST, "/api/payments/webhook").permitAll()
            .requestMatchers("/api/eval/actors",
                "/health", "/error", "/docs**", "/v3/api-docs/**", "/swagger-ui/**")
            .permitAll()
            // SSE streams are delivered and terminated on async/error servlet
            // dispatches. Permit those dispatcher types (on /api/orders/** only)
            // so an authenticated SSE stream doesn't throw AccessDenied when it
            // is closed or fails.
            .requestMatchers(RequestMatchers.allOf(
                    new DispatcherTypeRequestMatcher(DispatcherType.ASYNC),
                    new AntPathRequestMatcher("/api/orders/**")))
            .permitAll()
            .requestMatchers(RequestMatchers.allOf(
                    new DispatcherTypeRequestMatcher(DispatcherType.ERROR),
                    new AntPathRequestMatcher("/api/orders/**")))
            .permitAll()
            // The filter must run on async/error dispatches too, otherwise the
            // permit rules above never apply to stream close/failure paths.
            .shouldFilterAllDispatcherTypes(true)
            .anyRequest().authenticated())
        .exceptionHandling(eh -> eh
            .authenticationEntryPoint(entryPoint)
            .accessDeniedHandler(accessDeniedHandler))
        .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
        // Rate limiting runs before authentication so register/login/support/ask
        // are protected even for unauthenticated callers.
        .addFilterBefore(rateLimitingFilter, UsernamePasswordAuthenticationFilter.class);
    return http.build();
  }

  @Bean
  public PasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder();
  }

  /** Why: authentication is JWT-only (JwtAuthenticationFilter); an empty in-memory store prevents Spring Boot from auto-registering its default "user" account. */
  @Bean
  public UserDetailsService userDetailsService() {
    return new InMemoryUserDetailsManager();
  }
}
