package com.dennyroy.ledger_service.account;

import java.net.URI;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.dennyroy.ledger_service.security.CallerIdentity;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/accounts")
public class AccountController {

    private final AccountService service;

    public AccountController(AccountService service) {
        this.service = service;
    }

    /**
     * Creates an account owned by the calling client (Step 25). Returns 201
     * with a Location header pointing at it.
     */
    @PostMapping
    ResponseEntity<AccountResponse> create(
            @AuthenticationPrincipal Jwt token, @Valid @RequestBody CreateAccountRequest request) {
        String owner = CallerIdentity.clientId(token);
        long id = service.create(owner, request);
        return ResponseEntity.created(URI.create("/accounts/" + id)).body(service.get(id, owner));
    }

    /** The account with its recent ledger lines. Only its owner may read it (403 otherwise). */
    @GetMapping("/{id}")
    AccountResponse get(@AuthenticationPrincipal Jwt token, @PathVariable long id) {
        return service.get(id, CallerIdentity.clientId(token));
    }
}
