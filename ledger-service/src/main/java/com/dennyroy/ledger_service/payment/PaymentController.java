package com.dennyroy.ledger_service.payment;

import java.net.URI;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/payments")
public class PaymentController {

    /** Who is calling. Scopes idempotency keys (D16). Replaced by real auth in Phase 4. */
    public static final String CLIENT_ID_HEADER = "X-Client-Id";

    /** Set to "true" when the response is a stored result, not a new payment. */
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final PaymentService service;

    public PaymentController(PaymentService service) {
        this.service = service;
    }

    /**
     * Moves money between two accounts. 201 means the payment is committed.
     * Safe to retry with the same requestId: a repeat gets the same response.
     */
    @PostMapping
    ResponseEntity<Payment> create(
            @RequestHeader(CLIENT_ID_HEADER) @NotBlank @Size(max = 100) String clientId,
            @Valid @RequestBody CreatePaymentRequest request) {
        PaymentResult result = service.pay(clientId, request);
        Payment payment = result.payment();
        var response = ResponseEntity.created(URI.create("/payments/" + payment.id()));
        if (result.replayed()) {
            response.header(REPLAYED_HEADER, "true");
        }
        return response.body(payment);
    }
}
