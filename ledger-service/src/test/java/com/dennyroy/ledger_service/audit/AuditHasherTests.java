package com.dennyroy.ledger_service.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;

import org.junit.jupiter.api.Test;

/** Step 27: the audit entry hash on its own (D23). No Spring, no database. */
class AuditHasherTests {

    private static String randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private static final Instant AT = Instant.parse("2026-12-30T10:15:30.123456Z");
    private static final byte[] PREV = new byte[32];

    private final AuditHasher hasher = new AuditHasher(randomKey());

    private byte[] base() {
        return hasher.hash(7, AT, "harness", "PAYMENT_COMPLETED", "payment:42", "amount=100", PREV);
    }

    @Test
    void isA32ByteValueThatDependsOnlyOnTheInputs() {
        assertThat(base()).hasSize(32).isEqualTo(base());
    }

    @Test
    void everyFieldIsCovered() {
        byte[] otherPrev = PREV.clone();
        otherPrev[31] = 1;
        assertThat(hasher.hash(8, AT, "harness", "PAYMENT_COMPLETED", "payment:42", "amount=100", PREV)).isNotEqualTo(base());
        assertThat(hasher.hash(7, AT.plusNanos(1_000), "harness", "PAYMENT_COMPLETED", "payment:42", "amount=100", PREV)).isNotEqualTo(base());
        assertThat(hasher.hash(7, AT, "dashboard", "PAYMENT_COMPLETED", "payment:42", "amount=100", PREV)).isNotEqualTo(base());
        assertThat(hasher.hash(7, AT, "harness", "ACCOUNT_OPENED", "payment:42", "amount=100", PREV)).isNotEqualTo(base());
        assertThat(hasher.hash(7, AT, "harness", "PAYMENT_COMPLETED", "payment:43", "amount=100", PREV)).isNotEqualTo(base());
        assertThat(hasher.hash(7, AT, "harness", "PAYMENT_COMPLETED", "payment:42", "amount=1", PREV)).isNotEqualTo(base());
        assertThat(hasher.hash(7, AT, "harness", "PAYMENT_COMPLETED", "payment:42", "amount=100", otherPrev)).isNotEqualTo(base());
    }

    @Test
    void movingTextBetweenFieldsChangesTheHash() {
        // Length prefixes: "ab"+"c" is not "a"+"bc".
        assertThat(hasher.hash(1, AT, "ab", "c", "s", "d", PREV))
                .isNotEqualTo(hasher.hash(1, AT, "a", "bc", "s", "d", PREV));
    }

    @Test
    void timestampsAreHashedAtPostgresPrecision() {
        // PostgreSQL stores microseconds, so nanoseconds beyond that must not
        // matter, or every entry read back would look edited.
        assertThat(hasher.hash(7, AT.plusNanos(999), "harness", "PAYMENT_COMPLETED", "payment:42", "amount=100", PREV))
                .isEqualTo(base());
    }

    @Test
    void anotherKeyGivesAnotherHash() {
        var other = new AuditHasher(randomKey());

        assertThat(other.hash(7, AT, "harness", "PAYMENT_COMPLETED", "payment:42", "amount=100", PREV))
                .isNotEqualTo(base());
    }

    @Test
    void refusesToStartWithoutAKey() {
        assertThatThrownBy(() -> new AuditHasher(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No key configured in LEDGER_AUDIT_KEY");
    }
}
