package com.dennyroy.ledger_service.crypto;

/**
 * A stored encrypted value couldn't be decrypted: the bytes were altered,
 * moved from another row, or written under a different key. Never carries
 * the plaintext, the key, or the stored bytes.
 */
public class FieldDecryptionException extends RuntimeException {

    public FieldDecryptionException(String reason) {
        super("Could not decrypt stored field: " + reason);
    }
}
