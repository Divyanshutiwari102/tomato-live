package com.rideapp.support;

/**
 * Port for chatting with the LLM (M7 support). Swappable in tests so support
 * answers are deterministic and never hit a real model during the test suite.
 * orderId is the order already authorized for this request; tools only read
 * that order (and its rider), ignoring any ids the model chooses.
 */
public interface LlmClient {

  /** Why: one round-trip to the model; returns its raw text reply. */
  String chat(String system, String user, String orderId);
}
