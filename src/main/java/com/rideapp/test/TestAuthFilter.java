package com.rideapp.test;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;

/**
 * Test-only authentication filter (test profile only). Reads X-Test-User /
 * X-Test-Roles headers and builds a Spring authentication, so black-box tests
 * can call secured endpoints without a JWT. Runs before the Bearer filter.
 */
@Profile("test")
@Component
public class TestAuthFilter extends OncePerRequestFilter {

  private static final String USER_HEADER = "X-Test-User";
  private static final String ROLES_HEADER = "X-Test-Roles";

  @Override
  protected void doFilterInternal(@NonNull HttpServletRequest request,
                                  @NonNull HttpServletResponse response,
                                  @NonNull FilterChain chain)
      throws ServletException, IOException {
    String user = request.getHeader(USER_HEADER);
    if (user == null || user.isBlank()) {
      chain.doFilter(request, response);
      return;
    }
    var authorities = new ArrayList<SimpleGrantedAuthority>();
    String roles = request.getHeader(ROLES_HEADER);
    if (roles != null && !roles.isBlank()) {
      for (String role : roles.split(",")) {
        authorities.add(new SimpleGrantedAuthority("ROLE_" + role.trim()));
      }
    }
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(user, null, authorities));
    chain.doFilter(request, response);
  }
}
