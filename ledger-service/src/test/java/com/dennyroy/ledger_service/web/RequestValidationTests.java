package com.dennyroy.ledger_service.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.LedgerInvariants;
import com.dennyroy.ledger_service.security.TestTokens;

/**
 * Step 28: malformed, negative, oversized and missing-field requests each get
 * a clear 4xx problem response, with no stack trace or internals, and move no
 * money. Several of these were accepted before (see StrictJsonConfig).
 */
class RequestValidationTests extends IntegrationTestSupport {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    LedgerInvariants invariants;

    @LocalServerPort
    int serverPort;

    private ResponseEntity<Map<String, Object>> postJson(String path, String json) {
        return http.post().uri(path)
                .header("Authorization", "Bearer " + TestTokens.forClient(TEST_CLIENT))
                .contentType(MediaType.APPLICATION_JSON)
                .body(json)
                .retrieve().toEntity(JSON_OBJECT);
    }

    private long paymentCount() {
        return jdbc.sql("SELECT count(*) FROM payments").query(Long.class).single();
    }

    private static String rid() {
        return "val-" + UUID.randomUUID();
    }

    /** A problem response of this status and type that leaks nothing. */
    private static void assertProblem(ResponseEntity<Map<String, Object>> response, HttpStatus status, String type) {
        assertThat(response.getStatusCode()).isEqualTo(status);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody())
                .containsEntry("type", ApiExceptionHandler.PROBLEM_BASE + type)
                .containsEntry("status", status.value())
                .containsKeys("title", "detail")
                .doesNotContainKeys("trace", "exception", "path", "timestamp");
        assertNoInternals(String.valueOf(response.getBody()));
    }

    static void assertNoInternals(String body) {
        assertThat(body).doesNotContain("Exception", "at com.", "at org.", "at java.", "tools.jackson",
                "com.fasterxml", "java.lang", "org.springframework", "SQL", "PSQL");
    }

    // ---- malformed --------------------------------------------------------

    @Test
    void bodiesThatAreNotValidJsonGet400() {
        for (String body : List.of("{\"openingBalance\":", "not json", "{'openingBalance': 1}", "{\"openingBalance\":1} xyz")) {
            var response = postJson("/accounts", body);
            assertThat(response.getStatusCode()).as("body <%s>", body).isEqualTo(HttpStatus.BAD_REQUEST);
            assertProblem(response, HttpStatus.BAD_REQUEST, "malformed-request");
        }
    }

    @Test
    void aMissingBodyOrANonObjectGets400() {
        for (String body : List.of("", "null", "[]", "42", "\"text\"")) {
            var response = postJson("/payments", body);
            assertThat(response.getStatusCode()).as("body <%s>", body).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
            assertNoInternals(String.valueOf(response.getBody()));
        }
    }

    @Test
    void aFractionalAmountIsRejectedNotTruncated() {
        // Before Step 28 this paid 10 cents.
        long from = createAccount(1_000);
        long to = createAccount(0);
        long before = paymentCount();

        var response = postJson("/payments", """
                {"requestId":"%s","fromAccountId":%d,"toAccountId":%d,"amount":10.7}""".formatted(rid(), from, to));

        assertProblem(response, HttpStatus.BAD_REQUEST, "malformed-request");
        assertThat(response.getBody()).containsEntry("detail", "Field 'amount' must be a whole number");
        assertThat(paymentCount()).isEqualTo(before);
        assertThat(balanceOf(from)).isEqualTo(1_000);
    }

    @Test
    void numbersSentAsStringsAndViceVersaAreRejected() {
        long from = createAccount(1_000);
        long to = createAccount(0);

        var stringAmount = postJson("/payments", """
                {"requestId":"%s","fromAccountId":%d,"toAccountId":%d,"amount":"5"}""".formatted(rid(), from, to));
        var numericRequestId = postJson("/payments", """
                {"requestId":12345,"fromAccountId":%d,"toAccountId":%d,"amount":5}""".formatted(from, to));
        var booleanId = postJson("/payments", """
                {"requestId":"%s","fromAccountId":true,"toAccountId":%d,"amount":5}""".formatted(rid(), to));

        assertProblem(stringAmount, HttpStatus.BAD_REQUEST, "malformed-request");
        assertThat(stringAmount.getBody()).containsEntry("detail", "Field 'amount' must be a whole number");
        assertProblem(numericRequestId, HttpStatus.BAD_REQUEST, "malformed-request");
        assertThat(numericRequestId.getBody()).containsEntry("detail", "Field 'requestId' must be a string");
        assertProblem(booleanId, HttpStatus.BAD_REQUEST, "malformed-request");
        assertThat(balanceOf(from)).isEqualTo(1_000);
    }

    @Test
    void aDuplicatedFieldIsRejected() {
        // Before Step 28, {"amount":1,"amount":3} paid 3.
        long from = createAccount(1_000);
        long to = createAccount(0);

        var response = postJson("/payments", """
                {"requestId":"%s","fromAccountId":%d,"toAccountId":%d,"amount":1,"amount":3}""".formatted(rid(), from, to));

        assertProblem(response, HttpStatus.BAD_REQUEST, "malformed-request");
        assertThat(response.getBody()).containsEntry("detail", "A field appears more than once in the request body");
        assertThat(balanceOf(from)).isEqualTo(1_000);
    }

    @Test
    void aNumberTooBigForTheFieldIsRejected() {
        var response = postJson("/accounts", "{\"openingBalance\":99999999999999999999999}");

        assertProblem(response, HttpStatus.BAD_REQUEST, "malformed-request");
    }

    @Test
    void aNonNumericAccountIdInTheUrlGets400() {
        var response = get("/accounts/abc");

        assertProblem(response, HttpStatus.BAD_REQUEST, "invalid-parameter");
        assertThat(response.getBody()).containsEntry("detail", "The 'id' in the URL must be a whole number");
    }

    @Test
    void theWrongContentTypeGets415() {
        var response = http.post().uri("/accounts")
                .header("Authorization", "Bearer " + TestTokens.forClient(TEST_CLIENT))
                .contentType(MediaType.TEXT_PLAIN)
                .body("openingBalance=1")
                .retrieve().toEntity(JSON_OBJECT);

        assertProblem(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "unsupported-media-type");
    }

    // ---- negative and out of range ----------------------------------------

    @Test
    void negativeAndZeroValuesGet400NamingTheField() {
        long from = createAccount(1_000);
        long to = createAccount(0);
        long before = paymentCount();

        for (long amount : new long[] {0, -1, -5_000}) {
            var response = post("/payments", Map.of("requestId", rid(), "fromAccountId", from, "toAccountId", to, "amount", amount));
            assertProblem(response, HttpStatus.BAD_REQUEST, "validation-failed");
            assertThat(response.getBody()).containsEntry("detail", "Invalid value for: amount");
        }
        var negativeIds = post("/payments", Map.of("requestId", rid(), "fromAccountId", -1, "toAccountId", 0, "amount", 1));
        assertProblem(negativeIds, HttpStatus.BAD_REQUEST, "validation-failed");
        assertThat(negativeIds.getBody()).containsEntry("detail", "Invalid value for: fromAccountId, toAccountId");
        assertProblem(post("/accounts", Map.of("openingBalance", -1)), HttpStatus.BAD_REQUEST, "validation-failed");

        assertThat(paymentCount()).isEqualTo(before);
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void valuesOverTheLimitsGet400() {
        // Before Step 28 an opening balance of Long.MAX_VALUE was accepted,
        // and the next payment into that account overflowed.
        long from = createAccount(1_000);
        long to = createAccount(0);

        var hugeOpening = post("/accounts", Map.of("openingBalance", Long.MAX_VALUE));
        var hugePayment = post("/payments", Map.of("requestId", rid(), "fromAccountId", from, "toAccountId", to,
                "amount", Limits.MAX_PAYMENT_CENTS + 1));

        assertProblem(hugeOpening, HttpStatus.BAD_REQUEST, "validation-failed");
        assertThat(errors(hugeOpening)).containsExactly(Map.of("field", "openingBalance",
                "message", "must be at most " + Limits.MAX_OPENING_BALANCE_CENTS + " cents"));
        assertProblem(hugePayment, HttpStatus.BAD_REQUEST, "validation-failed");
        assertThat(post("/accounts", Map.of("openingBalance", Limits.MAX_OPENING_BALANCE_CENTS)).getStatusCode())
                .as("the limit itself is allowed").isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void badRequestIdsGet400NotA500() {
        // A NUL byte used to reach PostgreSQL and come back as a 500.
        long from = createAccount(1_000);
        long to = createAccount(0);

        for (String requestId : List.of("", " ", "has space", "nul\u0000byte", "tab\tchar", "ünïcode", "x".repeat(101))) {
            var response = post("/payments", Map.of("requestId", requestId, "fromAccountId", from, "toAccountId", to, "amount", 1));
            assertProblem(response, HttpStatus.BAD_REQUEST, "validation-failed");
            assertThat(errors(response)).extracting(e -> e.get("field")).containsOnly("requestId");
        }
        assertThat(post("/payments", Map.of("requestId", "x".repeat(100), "fromAccountId", from, "toAccountId", to,
                "amount", 1)).getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    @Test
    void theErrorDoesNotEchoTheRejectedValue() {
        var response = post("/accounts", Map.of("openingBalance", 0, "accountNumber", "secret-number-123"));

        assertProblem(response, HttpStatus.BAD_REQUEST, "validation-failed");
        assertThat(String.valueOf(response.getBody())).doesNotContain("secret-number-123");
    }

    // ---- missing fields ---------------------------------------------------

    @Test
    void everyMissingFieldIsListed() {
        var response = post("/payments", Map.of());

        assertProblem(response, HttpStatus.BAD_REQUEST, "validation-failed");
        assertThat(response.getBody()).containsEntry("detail", "Invalid value for: amount, fromAccountId, requestId, toAccountId");
        assertThat(errors(response)).extracting(e -> e.get("message")).containsOnly("must not be null");
    }

    @Test
    void explicitNullsCountAsMissing() {
        var response = postJson("/payments", "{\"requestId\":null,\"fromAccountId\":null,\"toAccountId\":1,\"amount\":1}");

        assertProblem(response, HttpStatus.BAD_REQUEST, "validation-failed");
        assertThat(response.getBody()).containsEntry("detail", "Invalid value for: fromAccountId, requestId");
    }

    // ---- oversized --------------------------------------------------------

    @Test
    void aBodyOverTheLimitGets413() {
        long accountsBefore = jdbc.sql("SELECT count(*) FROM accounts").query(Long.class).single();
        String big = "{\"openingBalance\":1,\"padding\":\"" + "a".repeat(20_000) + "\"}";

        var response = postJson("/accounts", big);

        assertProblem(response, HttpStatus.CONTENT_TOO_LARGE, "request-too-large");
        assertThat(jdbc.sql("SELECT count(*) FROM accounts").query(Long.class).single()).isEqualTo(accountsBefore);
    }

    @Test
    void aChunkedBodyOverTheLimitGets413Too() throws Exception {
        // No Content-Length: the limit is enforced while the body is read.
        byte[] big = ("{\"openingBalance\":1,\"padding\":\"" + "a".repeat(20_000) + "\"}").getBytes();
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + serverPort + "/accounts"))
                .header("Authorization", "Bearer " + TestTokens.forClient(TEST_CLIENT))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(big)))
                .build();

        HttpResponse<String> response;
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
        assertThat(response.body()).contains("request-too-large");
        assertNoInternals(response.body());
    }

    @Test
    void aNormalSizedBodyIsFine() {
        assertThat(postJson("/accounts", "{\"openingBalance\":1,\"padding\":\"" + "a".repeat(10_000) + "\"}")
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
    }

    // ---- authentication errors use the same format -------------------------

    @Test
    void unauthorizedAndForbiddenAreProblemResponsesWithTheBearerHeaderKept() {
        var noToken = getWithToken("/accounts/1", null);
        var wrongScope = getWithToken("/accounts/1", TestTokens.token(TEST_CLIENT).scopes(TestTokens.PAYMENTS_WRITE).encode());

        assertProblem(noToken, HttpStatus.UNAUTHORIZED, "unauthorized");
        assertThat(noToken.getHeaders().getFirst("WWW-Authenticate")).startsWith("Bearer");
        assertProblem(wrongScope, HttpStatus.FORBIDDEN, "forbidden");
        assertThat(wrongScope.getHeaders().getFirst("WWW-Authenticate")).contains("insufficient_scope");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> errors(ResponseEntity<Map<String, Object>> response) {
        return (List<Map<String, Object>>) response.getBody().get("errors");
    }
}
