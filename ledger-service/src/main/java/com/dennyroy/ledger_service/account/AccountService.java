package com.dennyroy.ledger_service.account;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dennyroy.ledger_service.crypto.FieldEncryptor;
import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.web.NotAccountOwnerException;
import com.dennyroy.ledger_service.web.NotFoundException;

@Service
public class AccountService {

    static final int RECENT_ENTRIES_LIMIT = 20;

    private final AccountRepository accounts;
    private final LedgerEntryRepository entries;
    private final FieldEncryptor encryptor;

    public AccountService(AccountRepository accounts, LedgerEntryRepository entries, FieldEncryptor encryptor) {
        this.accounts = accounts;
        this.entries = entries;
        this.encryptor = encryptor;
    }

    /**
     * The GCM associated data for an account number (D22): ties each
     * ciphertext to its column and row, so bytes copied from one account to
     * another fail to decrypt instead of showing the wrong number.
     */
    static String accountNumberContext(long accountId) {
        return "accounts.account_number:" + accountId;
    }

    /**
     * Creates the account, owned by {@code ownerClient}, and its OPENING_BALANCE
     * ledger line in one transaction, so "balance = sum of ledger lines"
     * (invariant 4) holds from creation (D11). The account number, if given,
     * is encrypted before it's written (Step 26).
     */
    @Transactional
    public long create(String ownerClient, CreateAccountRequest request) {
        long id = accounts.insert(ownerClient, request.openingBalance());
        if (request.accountNumber() != null) {
            accounts.setAccountNumberEnc(id, encryptor.encrypt(request.accountNumber(), accountNumberContext(id)));
        }
        if (request.openingBalance() > 0) {
            entries.insertOpeningBalance(id, request.openingBalance());
        }
        return id;
    }

    /**
     * The account, if {@code callerClient} owns it (Step 25): 404 if none, 403
     * if someone else's. The account number is decrypted only after the owner
     * check, so it's never decrypted for anyone else.
     */
    @Transactional(readOnly = true)
    public AccountResponse get(long id, String callerClient) {
        Account account = accounts.findById(id)
                .orElseThrow(() -> new NotFoundException("Account " + id + " does not exist"));
        if (!account.ownerClient().equals(callerClient)) {
            throw new NotAccountOwnerException(id);
        }
        String accountNumber = account.accountNumberEnc() == null
                ? null
                : encryptor.decrypt(account.accountNumberEnc(), accountNumberContext(id));
        return AccountResponse.from(account, accountNumber, entries.findRecentByAccount(id, RECENT_ENTRIES_LIMIT));
    }
}
