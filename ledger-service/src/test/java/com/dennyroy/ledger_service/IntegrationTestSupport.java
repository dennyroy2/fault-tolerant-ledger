package com.dennyroy.ledger_service;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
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
 *
 * Step 26: the encryption key is 32 random bytes generated when the tests
 * start, so no key is ever written into the repo, not even a test one.
 *
 * Step 31: {@code @AutoConfigureMetrics} turns metrics export back on
 * (Spring Boot tests leave it off by default), so /actuator/prometheus
 * exists as it does in the real service. It's here, not on the metrics
 * tests alone, so every test still shares one context.
 */
@AutoConfigureMetrics
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({TestcontainersConfiguration.class, TestSecurityConfiguration.class})
public abstract class IntegrationTestSupport {

    protected static final ParameterizedTypeReference<Map<String, Object>> JSON_OBJECT =
            new ParameterizedTypeReference<>() {};

    /** This test run's AES-256 key, base64 (D22). Different every run. */
    protected static final String TEST_ENCRYPTION_KEY = randomKey();

    /** This test run's audit-chain HMAC key (D23). Different every run. */
    protected static final String TEST_AUDIT_KEY = randomKey();

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    /** The service-wide sending limits during tests (Step 30). */
    protected static final long SERVICE_DAILY_SEND_CENTS = 100_000_000_000L;
    protected static final int SERVICE_PAYMENTS_PER_MINUTE = 1_000_000;

    @DynamicPropertySource
    static void encryptionKey(DynamicPropertyRegistry registry) {
        registry.add("ledger.encryption.key", () -> TEST_ENCRYPTION_KEY);
        registry.add("ledger.audit.key", () -> TEST_AUDIT_KEY);
        // Step 29: no scheduled reconciliation during tests; they run it themselves.
        registry.add("ledger.reconciliation.cron", () -> "-");
        // Step 30: service-wide limits high enough for the concurrency tests
        // (1,000 payments from one account at once). The limit tests give
        // their accounts low limits of their own instead.
        registry.add("ledger.limits.daily-send-cents", () -> SERVICE_DAILY_SEND_CENTS);
        registry.add("ledger.limits.payments-per-minute", () -> SERVICE_PAYMENTS_PER_MINUTE);
    }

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

    /** Opens an account owned by {@link #TEST_CLIENT} and returns its id. */
    protected long createAccount(long openingBalance) {
        return createAccountAs(TEST_CLIENT, openingBalance);
    }

    /** Opens an account owned by {@code clientId} (the owner is whoever's token opens it, Step 25). */
    protected long createAccountAs(String clientId, long openingBalance) {
        var response = post("/accounts", Map.of("openingBalance", openingBalance), clientId);
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("account creation failed: " + response);
        }
        return ((Number) response.getBody().get("id")).longValue();
    }

    /** Balance of an account owned by {@link #TEST_CLIENT}. */
    protected long balanceOf(long accountId) {
        return balanceOf(accountId, TEST_CLIENT);
    }

    /** Balance of an account, read through the API as its owner {@code clientId}. */
    protected long balanceOf(long accountId, String clientId) {
        var response = getWithToken("/accounts/" + accountId, TestTokens.forClient(clientId));
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("reading account " + accountId + " failed: " + response);
        }
        return ((Number) response.getBody().get("balance")).longValue();
    }
}
