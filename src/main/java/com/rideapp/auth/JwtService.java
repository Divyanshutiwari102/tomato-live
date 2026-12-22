package com.rideapp.auth;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Optional;

/**
 * Issues and validates short-lived JWTs. The token carries the user id, email
 * and role; Spring Security builds an {@code Authentication} from it on every
 * protected request.
 */
@Service
public class JwtService {

  private final SecretKey key;
  private final long ttlSeconds;

  public JwtService(@Value("${jwt.secret}") String secret,
                    @Value("${jwt.ttl-seconds:86400}") long ttlSeconds) {
    this.key = Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
    this.ttlSeconds = ttlSeconds;
  }

  /** Why: create a signed token the caller uses as a bearer token on protected calls. */
  public String generateToken(String userId, String email, String role) {
    Date now = new Date();
    Date expiry = new Date(now.getTime() + ttlSeconds * 1000);
    return Jwts.builder()
        .subject(userId)
        .claim("email", email)
        .claim("role", role)
        .issuedAt(now)
        .expiration(expiry)
        .signWith(key)
        .compact();
  }

  /** Why: verify signature + expiry and return the payload, or empty if the token is invalid/expired. */
  public Optional<JwtPayload> parse(String token) {
    try {
      Claims claims = Jwts.parser()
          .verifyWith(key)
          .build()
          .parseSignedClaims(token)
          .getPayload();
      return Optional.of(new JwtPayload(
          claims.getSubject(),
          claims.get("email", String.class),
          claims.get("role", String.class)));
    } catch (Exception e) {
      return Optional.empty();
    }
  }

  public record JwtPayload(String userId, String email, String role) {}
}
