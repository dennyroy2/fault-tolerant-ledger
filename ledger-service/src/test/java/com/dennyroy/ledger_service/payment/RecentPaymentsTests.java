package com.dennyroy.ledger_service.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.security.TestTokens;

/** Step 34: GET /payments/recent, the dashboard's view of the newest payments. */
class RecentPaymentsTests extends IntegrationTestSupport {

    private long pay(long from, long to, long amount) {
        var response = post("/payments", Map.of("requestId", "recent-" + UUID.randomUUID(),
                "fromAccountId", from, "toAccountId", to, "amount", amount));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return ((Number) response.getBody().get("id")).longValue();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> payments(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("payments");
    }

    @Test
    void newestFirstAcrossEveryOwnerWithoutRequestIds() {
        long a = createAccount(10_000);
        long b = createAccountAs("someone-else", 10_000);
        long first = pay(a, b, 101);
        long second = pay(a, b, 102);
        long third = pay(a, b, 103);

        var response = get("/payments/recent?limit=3");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("limit", 3);
        var rows = payments(response.getBody());
        assertThat(rows).extracting(r -> ((Number) r.get("id")).longValue()).containsExactly(third, second, first);
        assertThat(rows.get(0))
                .containsEntry("fromAccountId", (int) a)
                .containsEntry("toAccountId", (int) b)
                .containsEntry("amount", 103)
                .containsEntry("status", "COMPLETED")
                .containsKey("createdAt")
                .doesNotContainKey("requestId");
    }

    @Test
    void defaultsTo20() {
        long a = createAccount(100_000);
        long b = createAccount(0);
        for (int i = 0; i < 21; i++) {
            pay(a, b, 1);
        }
        var response = get("/payments/recent");
        assertThat(response.getBody()).containsEntry("limit", 20);
        assertThat(payments(response.getBody())).hasSize(20);
    }

    @Test
    void limitMustBeBetween1And100() {
        for (String bad : List.of("0", "101", "-5")) {
            var response = get("/payments/recent?limit=" + bad);
            assertThat(response.getStatusCode()).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
        assertThat(get("/payments/recent?limit=abc").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/payments/recent?limit=100").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void needsTheAuditReadScope() {
        assertThat(getWithToken("/payments/recent", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        String accountsReadOnly = TestTokens.token("dashboard").scopes(TestTokens.ACCOUNTS_READ).encode();
        assertThat(getWithToken("/payments/recent", accountsReadOnly).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        String auditRead = TestTokens.token("dashboard").scopes(TestTokens.AUDIT_READ).encode();
        assertThat(getWithToken("/payments/recent", auditRead).getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
