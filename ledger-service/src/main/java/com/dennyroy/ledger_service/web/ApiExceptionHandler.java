package com.dennyroy.ledger_service.web;

import java.net.URI;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.dennyroy.ledger_service.crypto.FieldDecryptionException;
import com.dennyroy.ledger_service.limits.LimitAboveServiceLimitException;
import com.dennyroy.ledger_service.limits.SendingLimitExceededException;
import com.dennyroy.ledger_service.payment.IdempotencyKeyReusedException;
import com.dennyroy.ledger_service.payment.InsufficientFundsException;
import com.dennyroy.ledger_service.payment.InvalidPaymentException;
import com.dennyroy.ledger_service.payment.PaymentController;

import tools.jackson.core.JacksonException;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.exc.MismatchedInputException;

/**
 * Turns every exception into an RFC 7807 "problem details" response
 * ({@code application/problem+json}) with a {@code type} under
 * {@link #PROBLEM_BASE} (Step 28, D24).
 *
 * Extending {@link ResponseEntityExceptionHandler} covers Spring's own errors
 * (validation, unreadable bodies, wrong media type...). The overrides below
 * make their bodies specific and safe: they say which field is wrong and why,
 * and never include a stack trace, an exception class, a parser message or
 * the rejected value. Anything unexpected is a generic 500; the details go
 * to the log only.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    public static final String PROBLEM_BASE = "https://ledger.example/problems/";

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    // ---- the ledger's own errors ----------------------------------------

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

    /**
     * Step 30 (D26). Over the daily limit: 422, because retrying soon won't
     * help. Over the velocity limit: 429 Too Many Requests with Retry-After,
     * the seconds until a slot frees up. Both say the limit and how much of
     * it is used; only the account's owner gets this far (the owner check
     * comes first), so that tells nobody else anything.
     */
    @ExceptionHandler(SendingLimitExceededException.class)
    ResponseEntity<ProblemDetail> handleSendingLimitExceeded(SendingLimitExceededException ex) {
        if (ex.kind() == SendingLimitExceededException.Kind.VELOCITY) {
            var body = problem(HttpStatus.TOO_MANY_REQUESTS, "velocity-limit-exceeded", "Too many payments",
                    ex.getMessage());
            body.setProperty("limit", ex.limit());
            body.setProperty("paymentsLastMinute", ex.used());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.retryAfterSeconds()))
                    .body(body);
        }
        var body = problem(HttpStatus.UNPROCESSABLE_CONTENT, "daily-limit-exceeded", "Daily sending limit exceeded",
                ex.getMessage());
        body.setProperty("limit", ex.limit());
        body.setProperty("sentLast24Hours", ex.used());
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(body);
    }

    @ExceptionHandler(LimitAboveServiceLimitException.class)
    ProblemDetail handleLimitAboveServiceLimit(LimitAboveServiceLimitException ex) {
        var body = problem(HttpStatus.BAD_REQUEST, "validation-failed", "Invalid request",
                "Invalid value for: " + ex.field());
        body.setProperty("errors", List.of(Map.of("field", ex.field(), "message", ex.getMessage())));
        return body;
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ProblemDetail handleIdempotencyKeyReused(IdempotencyKeyReusedException ex) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused", "Idempotency key reused", ex.getMessage());
    }

    @ExceptionHandler(InvalidPaymentException.class)
    ProblemDetail handleInvalidPayment(InvalidPaymentException ex) {
        return problem(HttpStatus.BAD_REQUEST, "invalid-payment", "Invalid payment", ex.getMessage());
    }

    /** Anything not handled above: a bug or an outage. Logged in full; the caller learns nothing about it. */
    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(Exception ex) {
        log.error("Unhandled exception", ex);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "Internal error",
                "Something went wrong on our side. It has been logged.");
    }

    // ---- request validation (Step 28) ------------------------------------

    /** Bean Validation failures: 400 listing every failing field, without the rejected values. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .sorted(Comparator.comparing(FieldError::getField))
                .map(e -> Map.of("field", e.getField(), "message", String.valueOf(e.getDefaultMessage())))
                .toList();
        String fields = errors.stream().map(e -> e.get("field")).distinct().collect(Collectors.joining(", "));
        ProblemDetail body = problem(HttpStatus.BAD_REQUEST, "validation-failed", "Invalid request",
                "Invalid value for: " + fields);
        body.setProperty("errors", errors);
        return ResponseEntity.badRequest().headers(headers).body(body);
    }

    /**
     * The body couldn't be turned into the request object: not JSON, the
     * wrong JSON type for a field, a duplicate key, trailing content, no body
     * at all, or too large (413). The detail names the field where possible
     * and never echoes the parser's own message.
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        RequestTooLargeException tooLarge = findCause(ex, RequestTooLargeException.class);
        if (tooLarge != null) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(problem(HttpStatus.CONTENT_TOO_LARGE,
                    "request-too-large", "Request too large", tooLarge.getMessage()));
        }
        return ResponseEntity.badRequest().headers(headers)
                .body(problem(HttpStatus.BAD_REQUEST, "malformed-request", "Malformed request", describe(ex)));
    }

    private static String describe(HttpMessageNotReadableException ex) {
        JacksonException jackson = findCause(ex, JacksonException.class);
        if (jackson == null) {
            return "The request body is missing or is not valid JSON";
        }
        String field = jsonPath(jackson);
        String message = String.valueOf(jackson.getOriginalMessage());
        if (message.startsWith("Duplicate Object property") || message.startsWith("Duplicate field")) {
            return "A field appears more than once in the request body";
        }
        if (message.startsWith("Trailing token")) {
            return "Unexpected content after the JSON object";
        }
        if (jackson instanceof MismatchedInputException mismatch && field != null) {
            Class<?> target = mismatch.getTargetType();
            String expected = target == null ? "another type"
                    : Number.class.isAssignableFrom(target) || target.isPrimitive() ? "a whole number"
                    : target == String.class ? "a string"
                    : "another type";
            return "Field '" + field + "' must be " + expected;
        }
        if (jackson instanceof DatabindException && field != null) {
            return "Field '" + field + "' has an invalid value";
        }
        if (jackson instanceof StreamReadException) {
            return "The request body is not valid JSON";
        }
        return "The request body could not be read";
    }

    /** "amount" or "a.b[0]" for the field the parser stopped at; null if none. */
    private static String jsonPath(JacksonException ex) {
        if (!(ex instanceof DatabindException db) || db.getPath().isEmpty()) {
            return null;
        }
        var sb = new StringBuilder();
        for (var ref : db.getPath()) {
            if (ref.getPropertyName() != null) {
                if (!sb.isEmpty()) {
                    sb.append('.');
                }
                sb.append(ref.getPropertyName());
            } else if (ref.getIndex() >= 0) {
                sb.append('[').append(ref.getIndex()).append(']');
            }
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /** A path or query parameter of the wrong type, e.g. GET /accounts/abc. */
    @Override
    protected ResponseEntity<Object> handleTypeMismatch(TypeMismatchException ex, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String name = ex.getPropertyName() == null ? "parameter" : "'" + ex.getPropertyName() + "'";
        return ResponseEntity.badRequest().headers(headers).body(problem(HttpStatus.BAD_REQUEST,
                "invalid-parameter", "Invalid parameter", "The " + name + " in the URL must be a whole number"));
    }

    /**
     * Every other Spring MVC error (415, 405, 406, ...): keep Spring's status
     * and safe detail, but give it a type under PROBLEM_BASE like the rest.
     */
    @Override
    protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        if (body instanceof ProblemDetail problem
                && (problem.getType() == null || problem.getType().toString().equals("about:blank"))) {
            HttpStatus status = HttpStatus.resolve(statusCode.value());
            if (status != null) {
                problem.setType(URI.create(PROBLEM_BASE + slug(status)));
            }
        }
        return super.createResponseEntity(body, headers, statusCode, request);
    }

    // ---- helpers ----------------------------------------------------------

    /** "Unsupported Media Type" becomes "unsupported-media-type". */
    public static String slug(HttpStatus status) {
        return status.getReasonPhrase().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
    }

    private static <T extends Throwable> T findCause(Throwable ex, Class<T> type) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return type.cast(t);
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }

    public static ProblemDetail problem(HttpStatus status, String type, String title, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(URI.create(PROBLEM_BASE + type));
        problem.setTitle(title);
        return problem;
    }
}
