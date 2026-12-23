package com.rideapp.payment;

import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Payment webhook (M6): public endpoint authenticated only by the signature.
 * Body: {"id","type":"payment.succeeded","data":{"order_id","amount"}}.
 * Header: X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>.
 * Verifies the signature in constant time, rejects timestamps older than 5
 * minutes, dedups by event id (replays change nothing), requires the amount to
 * equal the order total, and records the event + marks the order paid in one
 * transaction.
 */
@RestController
@RequestMapping("/api/payments/webhook")
public class PaymentWebhookController {

  private final PaymentService paymentService;
  private final ObjectMapper objectMapper;
  private final String secret;

  public PaymentWebhookController(PaymentService paymentService, ObjectMapper objectMapper,
                                  @org.springframework.beans.factory.annotation.Value("${payment.webhook.secret}") String secret) {
    this.paymentService = paymentService;
    this.objectMapper = objectMapper;
    this.secret = secret;
  }

  @PostMapping
  public ResponseEntity<Void> webhook(@RequestHeader(value = "X-Signature", required = false) String signature,
                                      @RequestBody byte[] body) {
    long t = parseAndVerify(signature, body);
    JsonNode node;
    try {
      node = objectMapper.readTree(body);
    } catch (Exception e) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "malformed JSON body");
    }
    String eventId = node.path("id").asText();
    String type = node.path("type").asText();
    JsonNode data = node.path("data");
    String orderId = data.path("order_id").asText();
    BigDecimal amount = data.path("amount").isNumber() ? data.path("amount").decimalValue() : null;
    if (eventId.isBlank() || type.isBlank() || orderId.isBlank() || amount == null) {
      throw new WebException(ErrorCode.VALIDATION_FAILED, "webhook body missing id/type/data.order_id/data.amount");
    }
    paymentService.handle(eventId, t, type, orderId, amount);
    return ResponseEntity.ok().build();
  }

  /** Why: constant-time HMAC verification; returns the event timestamp so the service can store it. Rejects missing, malformed or stale signatures with 401. */
  private long parseAndVerify(String signature, byte[] body) {
    if (signature == null || signature.isBlank()) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "missing X-Signature header");
    }
    String t = null, v1 = null;
    for (String part : signature.split(",")) {
      if (part.startsWith("t=")) {
        t = part.substring(2);
      } else if (part.startsWith("v1=")) {
        v1 = part.substring(3);
      }
    }
    if (t == null || v1 == null) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "malformed X-Signature header");
    }
    long ts;
    try {
      ts = Long.parseLong(t.trim());
    } catch (NumberFormatException e) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "malformed timestamp in X-Signature");
    }
    long now = Instant.now().getEpochSecond();
    if (Math.abs(now - ts) > 300) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "webhook timestamp older than 5 minutes");
    }
    byte[] expected;
    byte[] provided;
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      expected = mac.doFinal((t.trim() + "." + new String(body, StandardCharsets.UTF_8))
          .getBytes(StandardCharsets.UTF_8));
      provided = hexDecode(v1.trim());
    } catch (IllegalArgumentException e) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "malformed signature in X-Signature");
    } catch (Exception e) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "signature verification unavailable");
    }
    if (!MessageDigest.isEqual(expected, provided)) {
      throw new WebException(ErrorCode.INVALID_CREDENTIALS, "webhook signature does not match");
    }
    return ts;
  }

  /** Why: hex decode without external libraries. */
  private static byte[] hexDecode(String hex) {
    if (hex.length() % 2 != 0) {
      throw new IllegalArgumentException("odd hex length");
    }
    byte[] out = new byte[hex.length() / 2];
    for (int i = 0; i < hex.length(); i += 2) {
      out[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
          + Character.digit(hex.charAt(i + 1), 16));
    }
    return out;
  }
}
