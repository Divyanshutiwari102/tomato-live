package com.rideapp.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Integration tests for M1 auth + the eval hook against a real PostgreSQL
 * (Testcontainers). Flyway migrates the container database on startup.
 */
@SpringBootTest(webEnvironment = org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@Testcontainers
@TestPropertySource(properties = {
    "eval.hooks-enabled=true",
    "ADMIN_EMAIL=admin@example.com",
    "ADMIN_PASSWORD=Str0ngAdmin!",
})
class AuthEvalIntegrationTest {

  @Container
  static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15");

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("jwt.ttl-seconds", () -> "86400");
  }

  @Autowired
  private MockMvc mockMvc;

  @Autowired
  private ObjectMapper objectMapper;

  @Autowired
  private NamedParameterJdbcTemplate jdbc;

  private JsonNode parse(String body) throws Exception {
    return objectMapper.readTree(body);
  }

  private String tokenOf(JsonNode node) {
    return node.path("token").asText();
  }

  @Test
  void registerCustomerReturnsTokenAndRole() throws Exception {
    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new RegisterRequest("c1@example.com", "pass123", "customer"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("CUSTOMER"))
        .andExpect(jsonPath("$.token").isNotEmpty());
  }

  @Test
  void publicRegisterCannotCreateAdmin() throws Exception {
    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new RegisterRequest("adm@example.com", "pass123", "ADMIN"))))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
  }

  @Test
  void loginWithCorrectCredentialsReturnsToken() throws Exception {
    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new RegisterRequest("l1@example.com", "pass123", "CUSTOMER"))))
        .andExpect(status().isOk());

    mockMvc.perform(post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new LoginRequest("l1@example.com", "pass123"))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.token").isNotEmpty());
  }

  @Test
  void loginWithWrongPasswordReturnsInvalidCredentials() throws Exception {
    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new RegisterRequest("l2@example.com", "pass123", "CUSTOMER"))))
        .andExpect(status().isOk());

    mockMvc.perform(post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new LoginRequest("l2@example.com", "wrong"))))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.error.code").value("INVALID_CREDENTIALS"));
  }

  @Test
  void protectedEndpointWithoutTokenReturns401() throws Exception {
    mockMvc.perform(get("/api/auth/me"))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.error.code").value("TOKEN_INVALID"));
  }

  @Test
  void customerTokenAllowsMe() throws Exception {
    String token = registerAndLogin("m1@example.com", "pass123", "CUSTOMER");

    mockMvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("CUSTOMER"));
  }

  @Test
  void customerTokenIsForbiddenOnAdminEndpoint() throws Exception {
    String token = registerAndLogin("m2@example.com", "pass123", "CUSTOMER");

    mockMvc.perform(get("/api/auth/admin/me").header("Authorization", "Bearer " + token))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("FORBIDDEN"));
  }

  @Test
  void adminCanLoginAndAccessAdminEndpoint() throws Exception {
    String token = login("admin@example.com", "Str0ngAdmin!");

    mockMvc.perform(get("/api/auth/admin/me").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("ADMIN"));
  }

  @Test
  void evalActorsReturnsTokensForAllActors() throws Exception {
    String body = objectMapper.writeValueAsString(new ActorsRequest(2, 1, 1,
        new Near(12.97, 77.59), 2));

    JsonNode node = parse(mockMvc.perform(post("/api/eval/actors")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString());

    assertThat(node.path("riders").isArray()).isTrue();
    assertThat(node.path("riders").size()).isEqualTo(2);
    assertThat(node.path("restaurants").size()).isEqualTo(1);
    assertThat(node.path("customers").size()).isEqualTo(1);
    // every rider carries the requested capacity
    assertThat(node.path("riders").get(0).path("capacity").asInt()).isEqualTo(2);
    // every actor has a usable token
    assertThat(tokenOf(node.path("riders").get(0))).isNotBlank();
    assertThat(tokenOf(node.path("restaurants").get(0))).isNotBlank();
    assertThat(tokenOf(node.path("customers").get(0))).isNotBlank();
    // rider token works on a protected endpoint
    mockMvc.perform(get("/api/auth/me")
            .header("Authorization", "Bearer " + tokenOf(node.path("riders").get(0))))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("RIDER"));
  }

  @Test
  void repeatedEvalActorsCallsDoNotCollide() throws Exception {
    String body = objectMapper.writeValueAsString(new ActorsRequest(1, 0, 0,
        new Near(12.97, 77.59), 3));
    String id1 = parse(mockMvc.perform(post("/api/eval/actors")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString()).path("riders").get(0).path("id").asText();

    String id2 = parse(mockMvc.perform(post("/api/eval/actors")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString()).path("riders").get(0).path("id").asText();

    assertThat(id2).isNotEqualTo(id1);
  }

  @Test
  void evalActorsStoresRestaurantLocationFromNear() throws Exception {
    String body = objectMapper.writeValueAsString(new ActorsRequest(0, 1, 0,
        new Near(12.97, 77.59), 2));

    String id = parse(mockMvc.perform(post("/api/eval/actors")
            .contentType(MediaType.APPLICATION_JSON)
            .content(body))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString()).path("restaurants").get(0).path("id").asText();

    Double lat = jdbc.queryForObject(
        "SELECT latitude FROM restaurants WHERE id = CAST(:id AS uuid)",
        new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
            .addValue("id", id), Double.class);
    Double lng = jdbc.queryForObject(
        "SELECT longitude FROM restaurants WHERE id = CAST(:id AS uuid)",
        new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
            .addValue("id", id), Double.class);

    assertThat(lat).isEqualTo(12.97);
    assertThat(lng).isEqualTo(77.59);
  }

  @Test
  void badJsonReturns400() throws Exception {
    mockMvc.perform(post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{not valid json"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error.code").value("VALIDATION_FAILED"));
  }

  /* ---------- helpers ---------- */

  private String registerAndLogin(String email, String password, String role) throws Exception {
    mockMvc.perform(post("/api/auth/register")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new RegisterRequest(email, password, role))))
        .andExpect(status().isOk());
    return login(email, password);
  }

  private String login(String email, String password) throws Exception {
    JsonNode node = parse(mockMvc.perform(post("/api/auth/login")
            .contentType(MediaType.APPLICATION_JSON)
            .content(objectMapper.writeValueAsString(new LoginRequest(email, password))))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString());
    return tokenOf(node);
  }

  /* request DTOs (mirror the controller records) */
  record RegisterRequest(String email, String password, String role) {}
  record LoginRequest(String email, String password) {}
  record ActorsRequest(Integer riders, Integer restaurants, Integer customers, Near near, Integer rider_capacity) {}
  record Near(Double lat, Double lng) {}
}
