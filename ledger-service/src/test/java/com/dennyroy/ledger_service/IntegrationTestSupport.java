package com.dennyroy.ledger_service;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import com.dennyroy.ledger_service.security.TestSecurityConfiguration;
import com.dennyroy.ledger_service.security.TestTokens;

/**
 * Base class for integration tests: the real app on a random port, against
 * Testcontainers PostgreSQL and Kafka, called over real HTTP.
 *
 * Every test class extending this shares one Spring context (and one set of
 * containers), because the configuration is identical. Tests stay independent
 * by creating their own accounts instead of relying on a clean database.
 *
 * Step 24: every API call needs a JWT. The helpers below send one minted by
 * {@link TestTokens} (all scopes) unless a test says otherwise, and
 * {@link TestSecurityConfiguration} makes the app trust those tokens.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestSecurityConfiguration.class})
public abstract class IntegrationTestSupport {

    protected static final ParameterizedTypeReference<Map<String, Object>> JSON_OBJECT =
            new ParameterizedTypeReference<>() {};

    @LocalServerPort
    int port;

    protected RestClient http;

    @BeforeEach
    void setUpHttpClient() {
        http = RestClient.builder()
                .baseUrl("http://localhost:" + port)
                // Don't throw on 4xx/5xx: tests assert on the status themselves.
                .defaultStatusHandler(status -> true, (request, response) -> { })
                .build();
    }

    /** The OAuth2 client the helpers call as (the token's azp claim, Step 24). */
    protected static final String TEST_CLIENT = "test-client";

    protected ResponseEntity<Map<String, Object>> post(String path, Object body) {
        return post(path, body, TEST_CLIENT);
    }

    /** POST as a given client, with all scopes; {@code clientId == null} sends no token. */
    protected ResponseEntity<Map<String, Object>> post(String path, Object body, String clientId) {
        return postWithToken(path, body, clientId == null ? null : TestTokens.forClient(clientId));
    }

    /** POST with exactly this bearer token ({@code null}: no Authorization header). */
    protected ResponseEntity<Map<String, Object>> postWithToken(String path, Object body, String token) {
        var request = http.post().uri(path).body(body);
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        return request.retrieve().toEntity(JSON_OBJECT);
    }

    protected ResponseEntity<Map<String, Object>> get(String path) {
        return getWithToken(path, TestTokens.forClient(TEST_CLIENT));
    }

    /** GET with exactly this bearer token ({@code null}: no Authorization header). */
    protected ResponseEntity<Map<String, Object>> getWithToken(String path, String token) {
        var request = http.get().uri(path);
        if (token != null) {
            request = request.header("Authorization", "Bearer " + token);
        }
        return request.retrieve().toEntity(JSON_OBJECT);
    }

    /** Creates an account through the API and returns its id. */
    protected long createAccount(String owner, long openingBalance) {
        var response = post("/accounts", Map.of("ownerClient", owner, "openingBalance", openingBalance));
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("account creation failed: " + response);
        }
        return ((Number) response.getBody().get("id")).longValue();
    }

    protected long balanceOf(long accountId) {
        return ((Number) get("/accounts/" + accountId).getBody().get("balance")).longValue();
    }
}
