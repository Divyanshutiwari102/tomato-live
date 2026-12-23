package com.rideapp.payment;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

/**
 * Signs payment webhook payloads exactly as the mock provider does:
 * X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>.
 * Secret is whsec_aiopen_r2_test, shared with the deployed app via
 * PAYMENT_WEBHOOK_SECRET.
 */
public final class PaymentWebhookTestHelper {

  public static final String SECRET = "whsec_aiopen_r2_test";

  private PaymentWebhookTestHelper() {
  }

  public static String sign(byte[] body, long ts) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      return hex(mac.doFinal((ts + "." + new String(body, StandardCharsets.UTF_8))
          .getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new RuntimeException("cannot sign webhook", e);
    }
  }

  public static String header(String bodyJson, long ts) {
    return "t=" + ts + ",v1=" + sign(bodyJson.getBytes(StandardCharsets.UTF_8), ts);
  }

  private static String hex(byte[] bytes) {
    StringBuilder out = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      out.append("0123456789abcdef".charAt((b >> 4) & 0xF));
      out.append("0123456789abcdef".charAt(b & 0xF));
    }
    return out.toString();
  }
}
