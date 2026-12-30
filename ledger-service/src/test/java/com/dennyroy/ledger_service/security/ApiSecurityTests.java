package com.dennyroy.ledger_service.security;

import static com.dennyroy.ledger_service.security.TestTokens.ACCOUNTS_READ;
import static com.dennyroy.ledger_service.security.TestTokens.ACCOUNTS_WRITE;
import static com.dennyroy.ledger_service.security.TestTokens.PAYMENTS_WRITE;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.payment.PaymentController;

/**
 * Step 24: every API call needs a valid access token with the right scope.
 *
 * 401 (with a WWW-Authenticate: Bearer challenge) when there's no token or
 * it can't be trusted: missing, malformed, expired, signed by another key,
 * from another issuer, or meant for another service. 403 when the token is
 * valid but lacks the endpoint's scope. Rejected requests never move money.
 */
class ApiSecurityTests extends IntegrationTestSupport {

    private static Map<String, Object> payment(long from, long to) {
        return Map.of("requestId", "sec-" + UUID.randomUUID(), "fromAccountId", from, "toAccountId", to,
                "amount", 100);
    }

    private static String challenge(ResponseEntity<?> response) {
        return response.getHeaders().getFirst(HttpHeaders.WWW_AUTHENTICATE);
    }

    @Test
    void healthCheckNeedsNoToken() {
        assertThat(getWithToken("/actuator/health", null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void requestsWithoutATokenGet401() {
        long a = createAccount(10_000);
        long b = createAccount(0);

        var pay = postWithToken("/payments", payment(a, b), null);
        var open = postWithToken("/accounts", Map.of("openingBalance", 5), null);
        var read = getWithToken("/accounts/" + a, null);

        for (var response : new ResponseEntity<?>[] {pay, open, read}) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(challenge(response)).startsWith("Bearer");
        }
        assertThat(balanceOf(a)).isEqualTo(10_000);
    }

    @Test
    void untrustworthyTokensGet401() {
        long a = createAccount(10_000);
        long b = createAccount(0);
        var all = new String[] {PAYMENTS_WRITE, ACCOUNTS_READ, ACCOUNTS_WRITE};

        var tokens = Map.of(
                "malformed", "not-a-jwt",
                // Issued 10 minutes ago with a 5-minute lifetime: expired 5
                // minutes ago, well past the 60 s allowed clock skew.
                "expired", TestTokens.token(TEST_CLIENT).scopes(all).issuedAgo(Duration.ofMinutes(10)).encode(),
                "untrusted key", TestTokens.token(TEST_CLIENT).scopes(all).signedByUntrustedKey().encode(),
                "other issuer", TestTokens.token(TEST_CLIENT).scopes(all)
                        .issuer("http://localhost:8180/realms/someone-else").encode(),
                "other audience", TestTokens.token(TEST_CLIENT).scopes(all).audience("some-other-service").encode());

        tokens.forEach((what, token) -> {
            var response = postWithToken("/payments", payment(a, b), token);
            assertThat(response.getStatusCode()).as(what).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(challenge(response)).as(what).contains("error=\"invalid_token\"");
        });
        assertThat(balanceOf(a)).isEqualTo(10_000);
    }

    @Test
    void aTokenWhosePayloadWasEditedGets401() {
        // A read-only client rewrites its own token to grant itself
        // payments:write. The signature no longer matches the payload.
        long a = createAccount(10_000);
        long b = createAccount(0);
        String[] parts = TestTokens.token("dashboard").scopes(ACCOUNTS_READ).encode().split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)
                .replace("\"accounts:read\"", "\"accounts:read payments:write\"");
        assertThat(payload).contains("payments:write");
        String forged = parts[0] + "." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "." + parts[2];

        var response = postWithToken("/payments", payment(a, b), forged);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(challenge(response)).contains("error=\"invalid_token\"");
        assertThat(balanceOf(a)).isEqualTo(10_000);
    }

    @Test
    void tokensWithoutTheEndpointsScopeGet403() {
        long a = createAccount(10_000);
        long b = createAccount(0);
        String readOnly = TestTokens.token("dashboard").scopes(ACCOUNTS_READ).encode();
        String paymentsOnly = TestTokens.token("payment-client").scopes(PAYMENTS_WRITE).encode();

        var payWithReadOnly = postWithToken("/payments", payment(a, b), readOnly);
        var openWithReadOnly = postWithToken("/accounts", Map.of("openingBalance", 5), readOnly);
        var readWithPaymentsOnly = getWithToken("/accounts/" + a, paymentsOnly);

        for (var response : new ResponseEntity<?>[] {payWithReadOnly, openWithReadOnly, readWithPaymentsOnly}) {
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(challenge(response)).contains("error=\"insufficient_scope\"");
        }
        assertThat(balanceOf(a)).isEqualTo(10_000);
    }

    @Test
    void eachScopeIsEnoughForItsOwnEndpoint() {
        // Each client uses its own accounts (Step 25: only the owner may
        // send from or read an account).
        long a = createAccountAs("payment-client", 10_000);
        long b = createAccount(0);
        long dashboards = createAccountAs("dashboard", 0);

        assertThat(postWithToken("/payments", payment(a, b),
                TestTokens.token("payment-client").scopes(PAYMENTS_WRITE).encode()).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(getWithToken("/accounts/" + dashboards,
                TestTokens.token("dashboard").scopes(ACCOUNTS_READ).encode()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(postWithToken("/accounts", Map.of("openingBalance", 5),
                TestTokens.token("harness").scopes(ACCOUNTS_WRITE).encode()).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(b)).isEqualTo(100);
    }

    @Test
    void endpointsThatAreNotListedAreDeniedEvenWithAllScopes() {
        assertThat(get("/payments").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/actuator/env").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void theClientComesFromTheTokenNotFromAHeader() {
        // Before Step 24 the client was the X-Client-Id header, so a caller
        // could pick any identity. Now the header is ignored: the same token
        // with a different header is the same client, so the repeat is a replay.
        long a = createAccountAs("client-x", 10_000);
        long b = createAccount(0);
        var body = payment(a, b);
        String token = TestTokens.forClient("client-x");

        var first = http.post().uri("/payments").body(body)
                .header("Authorization", "Bearer " + token).header("X-Client-Id", "alice")
                .retrieve().toEntity(JSON_OBJECT);
        var second = http.post().uri("/payments").body(body)
                .header("Authorization", "Bearer " + token).header("X-Client-Id", "bob")
                .retrieve().toEntity(JSON_OBJECT);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(second.getHeaders().getFirst(PaymentController.REPLAYED_HEADER)).isEqualTo("true");
        assertThat(second.getBody().get("id")).isEqualTo(first.getBody().get("id"));
        assertThat(balanceOf(a, "client-x")).isEqualTo(9_900);
    }
}
