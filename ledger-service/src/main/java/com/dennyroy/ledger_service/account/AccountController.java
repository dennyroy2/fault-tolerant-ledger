package com.dennyroy.ledger_service.account;

import java.net.URI;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/accounts")
public class AccountController {

    private final AccountService service;

    public AccountController(AccountService service) {
        this.service = service;
    }

    /** Creates an account. Returns 201 with a Location header pointing at it. */
    @PostMapping
    ResponseEntity<AccountResponse> create(@Valid @RequestBody CreateAccountRequest request) {
        long id = service.create(request);
        return ResponseEntity.created(URI.create("/accounts/" + id)).body(service.get(id));
    }

    @GetMapping("/{id}")
    AccountResponse get(@PathVariable long id) {
        return service.get(id);
    }
}
