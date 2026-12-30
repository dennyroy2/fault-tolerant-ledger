package com.dennyroy.ledger_service.audit;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.dennyroy.ledger_service.crypto.Base64Keys;

/**
 * Computes an audit entry's hash (Step 27, D23):
 * HMAC-SHA256 over an unambiguous encoding of every field plus the previous
 * entry's hash.
 *
 * Keyed (HMAC) rather than a plain SHA-256: with a plain hash, anyone who can
 * write to the database could edit an entry and recompute every hash after
 * it, and the chain would look intact. Without {@code LEDGER_AUDIT_KEY} they
 * can't produce a hash the verifier accepts.
 *
 * Encoding: a version tag, then seq and the timestamp (in epoch microseconds,
 * PostgreSQL's precision) as 8-byte numbers, each text field as a 4-byte
 * length plus its UTF-8 bytes, then the 32-byte previous hash. Lengths make
 * the encoding unambiguous: ("ab","c") and ("a","bc") hash differently.
 */
@Component
public class AuditHasher {

    static final byte[] GENESIS_PREV_HASH = new byte[32];
    private static final String VERSION = "ledger-audit-v1";

    private final SecretKeySpec key;

    public AuditHasher(@Value("${ledger.audit.key:}") String base64Key) {
        this.key = new SecretKeySpec(Base64Keys.parse("LEDGER_AUDIT_KEY", base64Key), "HmacSHA256");
    }

    /** The timestamp as stored: PostgreSQL keeps microseconds, so hash exactly that. */
    static Instant storable(Instant t) {
        return t.truncatedTo(ChronoUnit.MICROS);
    }

    public byte[] hash(long seq, Instant occurredAt, String actor, String action, String subject,
            String details, byte[] prevHash) {
        var bytes = new ByteArrayOutputStream(256);
        try (var out = new DataOutputStream(bytes)) {
            writeText(out, VERSION);
            out.writeLong(seq);
            Instant t = storable(occurredAt);
            out.writeLong(t.getEpochSecond() * 1_000_000L + t.getNano() / 1_000);
            writeText(out, actor);
            writeText(out, action);
            writeText(out, subject);
            writeText(out, details);
            out.write(prevHash);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(bytes.toByteArray());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    public byte[] hash(AuditEntry e) {
        return hash(e.seq(), e.occurredAt(), e.actor(), e.action(), e.subject(), e.details(), e.prevHash());
    }

    private static void writeText(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }
}
