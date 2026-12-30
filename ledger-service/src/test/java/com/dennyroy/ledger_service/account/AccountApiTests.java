package com.dennyroy.ledger_service.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.security.TestTokens;

class AccountApiTests extends IntegrationTestSupport {

    @Test
    void createsAccountAndReadsItBack() {
        var created = post("/accounts", Map.of("openingBalance", 10_000), "client-a");

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        long id = ((Number) created.getBody().get("id")).longValue();
        assertThat(created.getHeaders().getLocation()).hasToString("/accounts/" + id);

        var read = getWithToken("/accounts/" + id, TestTokens.forClient("client-a"));

        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody())
                .containsEntry("ownerClient", "client-a")
                .containsEntry("balance", 10_000);
    }

    @Test
    void openingBalanceIsRecordedAsALedgerLine() {
        long id = createAccount(2_500);

        @SuppressWarnings("unchecked")
        var entries = (List<Map<String, Object>>) get("/accounts/" + id).getBody().get("recentEntries");

        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry).containsEntry("kind", "OPENING_BALANCE").containsEntry("amount", 2_500);
            assertThat(entry.get("paymentId")).isNull();
        });
    }

    @Test
    void twoAccountsAreIndependent() {
        long a = createAccount(100);
        long b = createAccount(200);

        assertThat(balanceOf(a)).isEqualTo(100);
        assertThat(balanceOf(b)).isEqualTo(200);
    }

    @Test
    void unknownAccountReturns404ProblemDetail() {
        var response = get("/accounts/999999999");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(response.getBody())
                .containsEntry("status", 404)
                .containsEntry("detail", "Account 999999999 does not exist");
    }

    @Test
    void rejectsNegativeOpeningBalance() {
        var response = post("/accounts", Map.of("openingBalance", -1));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void rejectsMissingOpeningBalance() {
        var response = post("/accounts", Map.of());

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }
}
