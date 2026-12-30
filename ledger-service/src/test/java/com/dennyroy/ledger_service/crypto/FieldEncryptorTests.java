package com.dennyroy.ledger_service.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;

import org.junit.jupiter.api.Test;

/** Step 26: the AES-256-GCM field encryptor on its own (D22). No Spring, no database. */
class FieldEncryptorTests {

    private static final String NUMBER = "GB29NWBK60161331926819";
    private static final String CONTEXT = "accounts.account_number:42";

    private static String randomKey(int bytes) {
        byte[] key = new byte[bytes];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private final FieldEncryptor encryptor = new FieldEncryptor(randomKey(32));

    @Test
    void decryptsWhatItEncrypted() {
        byte[] stored = encryptor.encrypt(NUMBER, CONTEXT);

        assertThat(encryptor.decrypt(stored, CONTEXT)).isEqualTo(NUMBER);
    }

    @Test
    void theStoredBytesAreVersionNonceCiphertextTagAndHoldNoPlaintext() {
        byte[] stored = encryptor.encrypt(NUMBER, CONTEXT);

        assertThat(stored[0]).isEqualTo(FieldEncryptor.KEY_VERSION);
        assertThat(stored).hasSize(NUMBER.length() + FieldEncryptor.OVERHEAD);
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain(NUMBER);
    }

    @Test
    void encryptingTheSameNumberTwiceGivesDifferentBytes() {
        // A fresh random nonce each time, so equal numbers don't look equal
        // in the database.
        assertThat(encryptor.encrypt(NUMBER, CONTEXT)).isNotEqualTo(encryptor.encrypt(NUMBER, CONTEXT));
    }

    @Test
    void changingAnyStoredByteMakesDecryptionFail() {
        byte[] stored = encryptor.encrypt(NUMBER, CONTEXT);

        for (int i = 0; i < stored.length; i++) {
            byte[] altered = stored.clone();
            altered[i] ^= 0x01;
            assertThatThrownBy(() -> encryptor.decrypt(altered, CONTEXT))
                    .as("byte %d flipped", i)
                    .isInstanceOf(FieldDecryptionException.class);
        }
    }

    @Test
    void aValueOnlyDecryptsInTheContextItWasWrittenFor() {
        byte[] stored = encryptor.encrypt(NUMBER, CONTEXT);

        assertThatThrownBy(() -> encryptor.decrypt(stored, "accounts.account_number:43"))
                .isInstanceOf(FieldDecryptionException.class)
                .hasMessageContaining("authentication failed");
    }

    @Test
    void anotherKeyCannotDecrypt() {
        byte[] stored = encryptor.encrypt(NUMBER, CONTEXT);
        var otherKey = new FieldEncryptor(randomKey(32));

        assertThatThrownBy(() -> otherKey.decrypt(stored, CONTEXT))
                .isInstanceOf(FieldDecryptionException.class)
                .hasMessageNotContaining(NUMBER);
    }

    @Test
    void truncatedOrForeignBytesAreRejected() {
        assertThatThrownBy(() -> encryptor.decrypt(new byte[5], CONTEXT)).isInstanceOf(FieldDecryptionException.class);
        assertThatThrownBy(() -> encryptor.decrypt(NUMBER.getBytes(StandardCharsets.UTF_8), CONTEXT))
                .isInstanceOf(FieldDecryptionException.class);
    }

    @Test
    void refusesToStartWithoutAValidKey() {
        assertThatThrownBy(() -> new FieldEncryptor(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No key configured in LEDGER_ENCRYPTION_KEY");
        assertThatThrownBy(() -> new FieldEncryptor(null)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new FieldEncryptor(randomKey(16)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("must decode to 32 bytes, not 16");
    }

    @Test
    void aMalformedKeyIsNotEchoedInTheError() {
        String notBase64 = "this-is-not-base64-but-looks-secret!!";

        assertThatThrownBy(() -> new FieldEncryptor(notBase64))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not valid base64")
                .hasMessageNotContaining(notBase64);
    }
}
