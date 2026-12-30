package com.dennyroy.ledger_service.security;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;

/**
 * Mints access tokens for tests, shaped like Keycloak's client-credentials
 * tokens (azp, scope, aud, iss, exp), signed with a key pair generated per
 * test run. {@link TestSecurityConfiguration} makes the app trust that key
 * instead of fetching Keycloak's.
 *
 * Every property can be made wrong on purpose, to test that the ledger
 * rejects it: expired, other signing key, other issuer, other audience,
 * missing scope.
 */
public final class TestTokens {

    /** Same values as application.yaml, so the real issuer and audience checks apply. */
    public static final String ISSUER = "http://localhost:8180/realms/ledger";
    public static final String AUDIENCE = "ledger-service";

    public static final String PAYMENTS_WRITE = "payments:write";
    public static final String ACCOUNTS_READ = "accounts:read";
    public static final String ACCOUNTS_WRITE = "accounts:write";
    public static final String AUDIT_READ = "audit:read";
    public static final String METRICS_READ = "metrics:read";

    /** The key the app trusts in tests. */
    static final KeyPair TRUSTED = newKeyPair();
    /** A key the app doesn't trust: same shape, different key. */
    static final KeyPair UNTRUSTED = newKeyPair();

    private TestTokens() {}

    public static RSAPublicKey trustedPublicKey() {
        return (RSAPublicKey) TRUSTED.getPublic();
    }

    /** A token for {@code clientId} with every scope. */
    public static String forClient(String clientId) {
        return token(clientId).scopes(PAYMENTS_WRITE, ACCOUNTS_READ, ACCOUNTS_WRITE, AUDIT_READ, METRICS_READ).encode();
    }

    public static Builder token(String clientId) {
        return new Builder(clientId);
    }

    public static final class Builder {
        private final String clientId;
        private String[] scopes = {};
        private String issuer = ISSUER;
        private String audience = AUDIENCE;
        private Instant issuedAt = Instant.now();
        private Duration lifetime = Duration.ofMinutes(5);
        private KeyPair keys = TRUSTED;

        private Builder(String clientId) {
            this.clientId = clientId;
        }

        public Builder scopes(String... scopes) {
            this.scopes = scopes;
            return this;
        }

        public Builder issuer(String issuer) {
            this.issuer = issuer;
            return this;
        }

        public Builder audience(String audience) {
            this.audience = audience;
            return this;
        }

        /** Issued {@code ago} in the past with the usual 5-minute lifetime. */
        public Builder issuedAgo(Duration ago) {
            this.issuedAt = Instant.now().minus(ago);
            return this;
        }

        public Builder signedByUntrustedKey() {
            this.keys = UNTRUSTED;
            return this;
        }

        public String encode() {
            RSAKey jwk = new RSAKey.Builder((RSAPublicKey) keys.getPublic())
                    .privateKey((RSAPrivateKey) keys.getPrivate())
                    .keyID(keys == TRUSTED ? "trusted" : "untrusted")
                    .build();
            var encoder = new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(jwk)));
            JwtClaimsSet claims = JwtClaimsSet.builder()
                    .issuer(issuer)
                    .audience(List.of(audience))
                    .subject("service-account-" + clientId)
                    .claim("azp", clientId)
                    .claim("scope", String.join(" ", scopes))
                    .id(UUID.randomUUID().toString())
                    .issuedAt(issuedAt)
                    .expiresAt(issuedAt.plus(lifetime))
                    .build();
            JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256).keyId(jwk.getKeyID()).build();
            return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        }
    }

    private static KeyPair newKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
