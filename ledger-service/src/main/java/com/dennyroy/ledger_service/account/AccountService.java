package com.dennyroy.ledger_service.account;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.web.NotAccountOwnerException;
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
     * Creates the account, owned by {@code ownerClient}, and its OPENING_BALANCE
     * ledger line in one transaction, so "balance = sum of ledger lines"
     * (invariant 4) holds from creation (D11).
     */
    @Transactional
    public long create(String ownerClient, CreateAccountRequest request) {
        long id = accounts.insert(ownerClient, request.openingBalance());
        if (request.openingBalance() > 0) {
            entries.insertOpeningBalance(id, request.openingBalance());
        }
        return id;
    }

    /** The account, if {@code callerClient} owns it (Step 25): 404 if none, 403 if someone else's. */
    @Transactional(readOnly = true)
    public AccountResponse get(long id, String callerClient) {
        Account account = accounts.findById(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " does not exist"));
        if (!account.ownerClient().equals(callerClient)) {
            throw new NotAccountOwnerException(id);
        }
        return AccountResponse.from(account, entries.findRecentByAccount(id, RECENT_ENTRIES_LIMIT));
    }
}
