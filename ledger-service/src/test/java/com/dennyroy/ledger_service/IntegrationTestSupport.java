package com.dennyroy.ledger_service;

import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * Base class for integration tests: the real app on a random port, against
 * Testcontainers PostgreSQL and Kafka, called over real HTTP.
 *
 * Every test class extending this shares one Spring context (and one set of
 * containers), because the configuration is identical. Tests stay independent
 * by creating their own accounts instead of relying on a clean database.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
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

    /** The client id sent by {@link #post(String, Object)} (X-Client-Id, Step 19). */
    protected static final String TEST_CLIENT = "test-client";

    protected ResponseEntity<Map<String, Object>> post(String path, Object body) {
        return post(path, body, TEST_CLIENT);
    }

    /** POST as a given client; {@code clientId == null} sends no X-Client-Id header. */
    protected ResponseEntity<Map<String, Object>> post(String path, Object body, String clientId) {
        var request = http.post().uri(path).body(body);
        if (clientId != null) {
            request = request.header("X-Client-Id", clientId);
        }
        return request.retrieve().toEntity(JSON_OBJECT);
    }

    protected ResponseEntity<Map<String, Object>> get(String path) {
        return http.get().uri(path).retrieve().toEntity(JSON_OBJECT);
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
