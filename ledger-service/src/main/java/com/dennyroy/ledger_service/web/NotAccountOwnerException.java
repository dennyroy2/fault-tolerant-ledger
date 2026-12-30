package com.dennyroy.ledger_service.web;

/**
 * Step 25: the caller tried to read, or send money from, an account that
 * belongs to another client. Mapped to HTTP 403.
 *
 * Deliberately not Spring Security's AccessDeniedException: that one is
 * handled by the security filter chain with an empty body, while this is a
 * business rule and gets an RFC 7807 problem body like the other errors.
 */
public class NotAccountOwnerException extends RuntimeException {

    public NotAccountOwnerException(long accountId) {
        super("Account " + accountId + " belongs to another client");
    }
}
