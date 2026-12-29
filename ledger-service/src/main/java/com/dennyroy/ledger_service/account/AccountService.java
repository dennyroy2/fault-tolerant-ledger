package com.dennyroy.ledger_service.account;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.web.NotFoundException;

@Service
public class AccountService {

    static final int RECENT_ENTRIES_LIMIT = 20;

    private final AccountRepository accounts;
    private final LedgerEntryRepository entries;

    public AccountService(AccountRepository accounts, LedgerEntryRepository entries) {
        this.accounts = accounts;
        this.entries = entries;
    }

    /**
     * Creates the account and its OPENING_BALANCE ledger line in one transaction,
     * so "balance = sum of ledger lines" (invariant 4) holds from creation (D11).
     */
    @Transactional
    public long create(CreateAccountRequest request) {
        long id = accounts.insert(request.ownerClient(), request.openingBalance());
        if (request.openingBalance() > 0) {
            entries.insertOpeningBalance(id, request.openingBalance());
        }
        return id;
    }

    @Transactional(readOnly = true)
    public AccountResponse get(long id) {
        Account account = accounts.findById(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " does not exist"));
        return AccountResponse.from(account, entries.findRecentByAccount(id, RECENT_ENTRIES_LIMIT));
    }
}
