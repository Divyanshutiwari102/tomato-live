package com.rideapp.support;

/**
 * Port for chatting with the LLM (M7 support). Swappable in tests so support
 * answers are deterministic and never hit a real model during the test suite.
 */
public interface LlmClient {

  /** Why: one round-trip to the model; returns its raw text reply. */
  String chat(String system, String user);
}
