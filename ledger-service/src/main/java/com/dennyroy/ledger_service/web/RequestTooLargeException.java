package com.dennyroy.ledger_service.web;

import java.io.IOException;

/** A request body grew past the limit while it was being read (Step 28). */
public class RequestTooLargeException extends IOException {

    public RequestTooLargeException(long limit) {
        super("Request body is larger than " + limit + " bytes");
    }
}
