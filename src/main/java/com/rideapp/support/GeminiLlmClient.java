package com.rideapp.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rideapp.common.ErrorCode;
import com.rideapp.common.WebException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Calls the Gemini REST API (default model gemini-2.5-flash) for M7 support
 * answers. Registered only when llm.api-key is set; without it SupportService
 * answers from a deterministic template, so the feature degrades gracefully
 * without a model key and never blocks context startup.
 */
@Service
@ConditionalOnProperty(name = "llm.api-key", matchIfMissing = false)
public class GeminiLlmClient implements LlmClient {

  private final RestTemplate rest;
  private final ObjectMapper objectMapper;
  private final String apiKey;
  private final String model;

  public GeminiLlmClient(ObjectMapper objectMapper,
                         @Value("${llm.api-key:}") String apiKey,
                         @Value("${llm.model:gemini-2.5-flash}") String model) {
    this.rest = new RestTemplate();
    this.objectMapper = objectMapper;
    this.apiKey = apiKey;
    this.model = model;
  }

  @Override
  public String chat(String system, String user) {
    if (apiKey == null || apiKey.isBlank()) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "no LLM API key configured");
    }
    try {
      List<Map<String, String>> systemParts = new ArrayList<>();
      systemParts.add(Map.of("text", system));
      List<Map<String, Object>> userParts = new ArrayList<>();
      userParts.add(Map.of("text", user));
      Map<String, Object> request = new LinkedHashMap<>();
      request.put("systemInstruction", Map.of("parts", systemParts));
      request.put("contents", List.of(Map.of("role", "user", "parts", userParts)));
      String url = "https://generativelanguage.googleapis.com/v1beta/models/%s:generateContent?key=%s"
          .formatted(model, apiKey);
      String response = rest.postForObject(url, request, String.class);
      JsonNode node = objectMapper.readTree(response);
      return node.path("candidates").path(0).path("content").path("parts").path(0).path("text").asText("");
    } catch (WebException e) {
      throw e;
    } catch (Exception e) {
      throw new WebException(ErrorCode.INTERNAL_ERROR, "LLM call failed: " + e.getMessage());
    }
  }
}
