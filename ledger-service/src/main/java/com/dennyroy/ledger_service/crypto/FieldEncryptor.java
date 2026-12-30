package com.dennyroy.ledger_service.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Encrypts sensitive fields before they're stored (Step 26, D22).
 *
 * AES-256-GCM with a fresh random 96-bit nonce per value. The stored bytes are
 * {@code version (1) | nonce (12) | ciphertext | tag (16)}. GCM authenticates
 * as well as encrypts: a changed byte, a different key, or a different
 * {@code context} makes {@link #decrypt} fail instead of returning garbage.
 *
 * {@code context} is bound into each value as GCM "associated data". Callers
 * pass something that identifies where the value lives (table, column, row
 * id), so a ciphertext copied into another row won't decrypt there.
 *
 * The key comes from the {@code LEDGER_ENCRYPTION_KEY} environment variable
 * (base64 of 32 random bytes) and never from the repo. The service refuses to
 * start without a valid key rather than storing anything unencrypted.
 */
@Component
public class FieldEncryptor {

    /** First byte of every stored value; lets a later key rotation tell keys apart. */
    static final byte KEY_VERSION = 1;
    static final int NONCE_BYTES = 12;
    static final int TAG_BITS = 128;

    /** Bytes added to the plaintext's length: version + nonce + tag. */
    public static final int OVERHEAD = 1 + NONCE_BYTES + TAG_BITS / 8;

    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    public FieldEncryptor(@Value("${ledger.encryption.key:}") String base64Key) {
        this.key = parseKey(base64Key);
    }

    private static SecretKey parseKey(String base64Key) {
        return new SecretKeySpec(Base64Keys.parse("LEDGER_ENCRYPTION_KEY", base64Key), "AES");
    }

    public byte[] encrypt(String plaintext, String context) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(context));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(1 + NONCE_BYTES + sealed.length)
                    .put(KEY_VERSION).put(nonce).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM encryption failed", e);
        }
    }

    public String decrypt(byte[] stored, String context) {
        if (stored == null || stored.length < OVERHEAD) {
            throw new FieldDecryptionException("stored value is too short to be a ciphertext");
        }
        if (stored[0] != KEY_VERSION) {
            throw new FieldDecryptionException("unknown key version " + stored[0]);
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, stored, 1, NONCE_BYTES));
            cipher.updateAAD(aad(context));
            byte[] plain = cipher.doFinal(stored, 1 + NONCE_BYTES, stored.length - 1 - NONCE_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (javax.crypto.AEADBadTagException e) {
            throw new FieldDecryptionException("authentication failed (wrong key, wrong row, or altered bytes)");
        } catch (GeneralSecurityException e) {
            throw new FieldDecryptionException("AES-GCM decryption failed: " + e.getClass().getSimpleName());
        }
    }

    private static byte[] aad(String context) {
        return context.getBytes(StandardCharsets.UTF_8);
    }
}
