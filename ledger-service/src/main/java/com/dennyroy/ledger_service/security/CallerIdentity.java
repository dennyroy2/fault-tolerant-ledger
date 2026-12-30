package com.dennyroy.ledger_service.security;

import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Who is calling, taken from the verified access token (Step 24).
 *
 * Before Step 24 this came from an X-Client-Id header that any caller could
 * set to anything. Now it's the OAuth2 client the token was issued to, so a
 * client can't claim to be another one. It scopes idempotency keys (D16) and,
 * from Step 25, account ownership.
 */
public final class CallerIdentity {

    private CallerIdentity() {}

    /**
     * The client id: {@code azp} (authorized party), which Keycloak sets to
     * the client that requested the token, else {@code client_id}, else the
     * subject.
     */
    public static String clientId(Jwt jwt) {
        for (String claim : new String[] {"azp", "client_id"}) {
            String value = jwt.getClaimAsString(claim);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        String subject = jwt.getSubject();
        if (subject == null || subject.isBlank()) {
            throw new IllegalStateException("token has no azp, client_id or sub claim");
        }
        return subject;
    }
}
