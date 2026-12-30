package com.dennyroy.ledger_service.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.LedgerInvariants;
import com.dennyroy.ledger_service.security.TestTokens;

/**
 * Step 25: every account belongs to the client whose token opened it. Only
 * that client can read it or move money out of it; anyone can pay into it.
 * Another client's account is a 403 problem response, and nothing moves.
 */
class AccountOwnershipTests extends IntegrationTestSupport {

    private static final String A = "client-a";
    private static final String B = "client-b";

    @Autowired
    LedgerInvariants invariants;

    private static Map<String, Object> payment(String requestId, long from, long to, long amount) {
        return Map.of("requestId", requestId, "fromAccountId", from, "toAccountId", to, "amount", amount);
    }

    private static String newRequestId() {
        return "own-" + UUID.randomUUID();
    }

    @Test
    void theOwnerIsTheClientThatOpenedTheAccountNotTheBody() {
        // B tries to open an account in A's name: the field is ignored.
        var created = post("/accounts", Map.of("ownerClient", A, "openingBalance", 500), B);

        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(created.getBody()).containsEntry("ownerClient", B);
    }

    @Test
    void clientBCannotReadClientAsAccount() {
        long aAccount = createAccountAs(A, 10_000);

        var byB = getWithToken("/accounts/" + aAccount, TestTokens.forClient(B));
        var byA = getWithToken("/accounts/" + aAccount, TestTokens.forClient(A));

        assertThat(byB.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(byB.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
        assertThat(byB.getBody())
                .containsEntry("title", "Not your account")
                .containsEntry("detail", "Account " + aAccount + " belongs to another client")
                .doesNotContainKey("balance");
        assertThat(byA.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void clientBCannotSendMoneyFromClientAsAccount() {
        long aAccount = createAccountAs(A, 10_000);
        long bAccount = createAccountAs(B, 0);

        var response = post("/payments", payment(newRequestId(), aAccount, bAccount, 2_500), B);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody()).containsEntry("title", "Not your account");
        assertThat(balanceOf(aAccount, A)).isEqualTo(10_000);
        assertThat(balanceOf(bAccount, B)).isZero();
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void anyoneCanPayIntoAnotherClientsAccount() {
        long aAccount = createAccountAs(A, 0);
        long bAccount = createAccountAs(B, 1_000);

        var response = post("/payments", payment(newRequestId(), bAccount, aAccount, 300), B);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(balanceOf(aAccount, A)).isEqualTo(300);
        assertThat(balanceOf(bAccount, B)).isEqualTo(700);
    }

    @Test
    void aRefusedPaymentDoesNotUseUpTheRequestId() {
        // The 403 rolls back the whole transaction, idempotency key included,
        // so B's corrected request with the same id goes through (and isn't a
        // replay of the refusal).
        long aAccount = createAccountAs(A, 10_000);
        long bAccount = createAccountAs(B, 10_000);
        String requestId = newRequestId();

        assertThat(post("/payments", payment(requestId, aAccount, bAccount, 100), B).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        var corrected = post("/payments", payment(requestId, bAccount, aAccount, 100), B);

        assertThat(corrected.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(corrected.getHeaders().containsHeader("Idempotent-Replayed")).isFalse();
        assertThat(balanceOf(aAccount, A)).isEqualTo(10_100);
    }

    @Test
    void unknownAccountsAreStill404() {
        long bAccount = createAccountAs(B, 1_000);

        assertThat(getWithToken("/accounts/999999999", TestTokens.forClient(B)).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(post("/payments", payment(newRequestId(), 999_999_999L, bAccount, 1), B).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }
}
