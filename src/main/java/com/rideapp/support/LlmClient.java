package com.rideapp.support;

/**
 * Port for chatting with the LLM (M7 support). Swappable in tests so support
 * answers are deterministic and never hit a real model during the test suite.
 * The snapshot is the single source of truth for the model: it is built by
 * SupportService from real DB/Redis data and flows into the prompt, the tools
 * and the template identically.
 */
public interface LlmClient {

  /** Why: one round-trip to the model; returns its raw text reply. */
  String chat(String system, String user, OrderSnapshot snapshot);
}
