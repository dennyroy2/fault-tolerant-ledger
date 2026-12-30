package com.dennyroy.ledger_service.crypto;

import java.util.Base64;

/** Parses a 32-byte key given as base64 in an environment variable (D22, D23). */
public final class Base64Keys {

    public static final int KEY_BYTES = 32;

    private Base64Keys() {
    }

    /**
     * Decodes {@code base64Key}, or fails with a message that names
     * {@code envVar} and says how to make a key, never echoing the value.
     */
    public static byte[] parse(String envVar, String base64Key) {
        String howTo = "Set " + envVar + " to 32 random bytes, base64-encoded "
                + "(e.g. `openssl rand -base64 32`). See README, \"Running it\".";
        if (base64Key == null || base64Key.isBlank()) {
            throw new IllegalStateException("No key configured in " + envVar + ". " + howTo);
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64Key.strip());
        } catch (IllegalArgumentException e) {
            // Don't put the value, or the decoder's message about it, in the error.
            throw new IllegalStateException(envVar + " is not valid base64. " + howTo);
        }
        if (raw.length != KEY_BYTES) {
            throw new IllegalStateException(envVar + " must decode to " + KEY_BYTES
                    + " bytes, not " + raw.length + ". " + howTo);
        }
        return raw;
    }
}
