package com.dennyroy.ledger_service.payment;

import java.net.URI;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.dennyroy.ledger_service.security.CallerIdentity;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/payments")
public class PaymentController {

    /** Set to "true" when the response is a stored result, not a new payment. */
    public static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final PaymentService service;

    public PaymentController(PaymentService service) {
        this.service = service;
    }

    /**
     * Moves money between two accounts. 201 means the payment is committed.
     * Safe to retry with the same requestId: a repeat gets the same response.
     * Idempotency keys are scoped to the calling client, which comes from
     * the access token (Step 24), not from anything the caller can set.
     */
    @PostMapping
    ResponseEntity<Payment> create(
            @AuthenticationPrincipal Jwt token,
            @Valid @RequestBody CreatePaymentRequest request) {
        PaymentResult result = service.pay(CallerIdentity.clientId(token), request);
        Payment payment = result.payment();
        var response = ResponseEntity.created(URI.create("/payments/" + payment.id()));
        if (result.replayed()) {
            response.header(REPLAYED_HEADER, "true");
        }
        return response.body(payment);
    }
}
