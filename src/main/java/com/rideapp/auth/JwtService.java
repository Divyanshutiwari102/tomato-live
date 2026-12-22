package com.rideapp.auth;

import org.springframework.stereotype.Service;

/**
 * Skeleton JWT service (jjwt 0.12.7 dependency present in pom.xml).
 * Token issuance/verification is implemented during the auth feature; until
 * then every method throws so the skeleton never issues or accepts fake tokens.
 */
@Service
public class JwtService {

  public String generateToken(String userId, java.util.List<String> roles) {
    throw new UnsupportedOperationException("JWT issuance is not implemented yet");
  }

  public java.util.Optional<String> validateToken(String token) {
    throw new UnsupportedOperationException("JWT validation is not implemented yet");
  }
}
