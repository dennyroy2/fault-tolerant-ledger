package com.dennyroy.ledger_service.web;

import java.net.URI;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.dennyroy.ledger_service.crypto.FieldDecryptionException;
import com.dennyroy.ledger_service.payment.IdempotencyKeyReusedException;
import com.dennyroy.ledger_service.payment.InsufficientFundsException;
import com.dennyroy.ledger_service.payment.InvalidPaymentException;
import com.dennyroy.ledger_service.payment.PaymentController;

/**
 * Turns exceptions into RFC 7807 "problem details" responses
 * ({@code application/problem+json}).
 *
 * Extending {@link ResponseEntityExceptionHandler} also covers Spring's own
 * errors (validation failures, malformed JSON, wrong HTTP method) in the same
 * format, with no stack traces in the response body.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    public static final String PROBLEM_BASE = "https://ledger.example/problems/";

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail handleNotFound(NotFoundException ex) {
        return problem(HttpStatus.NOT_FOUND, "not-found", "Not found", ex.getMessage());
    }

    @ExceptionHandler(NotAccountOwnerException.class)
    ProblemDetail handleNotAccountOwner(NotAccountOwnerException ex) {
        return problem(HttpStatus.FORBIDDEN, "not-account-owner", "Not your account", ex.getMessage());
    }

    /**
     * A stored ciphertext that won't decrypt (Step 26): altered bytes, bytes
     * copied from another row, or a different key. It's our fault, not the
     * caller's, so 500. The reason goes to the log; the response says nothing
     * about the data.
     */
    @ExceptionHandler(FieldDecryptionException.class)
    ProblemDetail handleFieldDecryption(FieldDecryptionException ex) {
        log.error("{}", ex.getMessage());
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "stored-data-unreadable", "Stored data unreadable",
                "A stored field could not be decrypted. This has been logged.");
    }

    @ExceptionHandler(InsufficientFundsException.class)
    ResponseEntity<ProblemDetail> handleInsufficientFunds(InsufficientFundsException ex) {
        var body = problem(HttpStatus.UNPROCESSABLE_CONTENT, "insufficient-funds", "Insufficient funds", ex.getMessage());
        var response = ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT);
        if (ex.replayed()) {
            response.header(PaymentController.REPLAYED_HEADER, "true");
        }
        return response.body(body);
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ProblemDetail handleIdempotencyKeyReused(IdempotencyKeyReusedException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused", "Idempotency key reused", ex.getMessage());
    }

    @ExceptionHandler(InvalidPaymentException.class)
    ProblemDetail handleInvalidPayment(InvalidPaymentException ex) {
        return problem(HttpStatus.BAD_REQUEST, "invalid-payment", "Invalid payment", ex.getMessage());
    }

    public static ProblemDetail problem(HttpStatus status, String type, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(PROBLEM_BASE + type));
        problem.setTitle(title);
        return problem;
    }
}
