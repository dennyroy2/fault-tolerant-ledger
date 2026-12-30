package com.dennyroy.ledger_service.account;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.crypto.FieldEncryptor;
import com.dennyroy.ledger_service.security.TestTokens;

/**
 * Step 26: the account number is encrypted at rest. The database row holds
 * only AES-GCM ciphertext; the owner reads the plaintext back through the API.
 */
class AccountNumberEncryptionTests extends IntegrationTestSupport {

    private static final String NUMBER = "DE89370400440532013000";

    @Autowired
    JdbcClient jdbc;

    private long openWithNumber(String clientId, String accountNumber) {
        var response = post("/accounts", Map.of("openingBalance", 1_000, "accountNumber", accountNumber), clientId);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return ((Number) response.getBody().get("id")).longValue();
    }

    /** The column exactly as PostgreSQL stores it, bypassing the application. */
    private byte[] rawColumn(long accountId) {
        return jdbc.sql("SELECT account_number_enc FROM accounts WHERE id = :id")
                .param("id", accountId)
                .query((rs, n) -> rs.getBytes(1))
                .list()
                .getFirst();   // not single(): it rejects a NULL value, and NULL is a valid answer here
    }

    @Test
    void theDatabaseHoldsCiphertextAndTheApiReturnsThePlaintext() {
        long id = openWithNumber(TEST_CLIENT, NUMBER);

        byte[] stored = rawColumn(id);
        assertThat(stored).isNotNull();
        assertThat(stored[0]).as("key version byte").isEqualTo((byte) 1);
        assertThat(stored).hasSize(NUMBER.length() + FieldEncryptor.OVERHEAD);
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(NUMBER);
        // Not hidden anywhere else in the row either (e.g. as text).
        String wholeRow = jdbc.sql("SELECT a::text FROM accounts a WHERE id = :id").param("id", id)
                .query(String.class).single();
        assertThat(wholeRow).doesNotContain(NUMBER);

        var read = get("/accounts/" + id);
        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(read.getBody()).containsEntry("accountNumber", NUMBER);
    }

    @Test
    void theSameNumberOnTwoAccountsIsStoredDifferently() {
        long first = openWithNumber(TEST_CLIENT, NUMBER);
        long second = openWithNumber(TEST_CLIENT, NUMBER);

        assertThat(rawColumn(first)).isNotEqualTo(rawColumn(second));
    }

    @Test
    void ciphertextCopiedToAnotherAccountDoesNotDecryptThere() {
        // Someone with database access moves A's encrypted number onto B's
        // row. The ciphertext is bound to A's row id, so reading B fails
        // loudly instead of showing A's number.
        long a = openWithNumber(TEST_CLIENT, NUMBER);
        long b = openWithNumber(TEST_CLIENT, "12345678");
        jdbc.sql("UPDATE accounts SET account_number_enc = (SELECT account_number_enc FROM accounts WHERE id = :a) WHERE id = :b")
                .param("a", a).param("b", b).update();

        var read = get("/accounts/" + b);

        assertThat(read.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(read.getBody())
                .containsEntry("title", "Stored data unreadable")
                .doesNotContainKey("accountNumber");
        assertThat(read.getBody().toString()).doesNotContain(NUMBER).doesNotContain("12345678");
        assertThat(get("/accounts/" + a).getBody()).containsEntry("accountNumber", NUMBER);
    }

    @Test
    void anAccountWithoutANumberStoresNothing() {
        long id = createAccount(500);

        assertThat(rawColumn(id)).isNull();
        assertThat(get("/accounts/" + id).getBody()).containsEntry("accountNumber", null);
    }

    @Test
    void anotherClientNeverSeesTheNumber() {
        long id = openWithNumber("client-a", NUMBER);

        var byB = getWithToken("/accounts/" + id, TestTokens.forClient("client-b"));

        assertThat(byB.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(byB.getBody().toString()).doesNotContain(NUMBER);
    }

    @Test
    void malformedAccountNumbersAreRejected() {
        for (String bad : new String[] {"1234567", "de89370400440532013000", "DE89 3704 0044", "X".repeat(35)}) {
            var response = post("/accounts", Map.of("openingBalance", 0, "accountNumber", bad));
            assertThat(response.getStatusCode()).as(bad).isEqualTo(HttpStatus.BAD_REQUEST);
        }
    }
}
