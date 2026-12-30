package com.dennyroy.ledger_service.account;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.dennyroy.ledger_service.audit.AuditLog;
import com.dennyroy.ledger_service.crypto.FieldEncryptor;
import com.dennyroy.ledger_service.ledger.LedgerEntryRepository;
import com.dennyroy.ledger_service.limits.SendingLimits;
import com.dennyroy.ledger_service.web.NotAccountOwnerException;
import com.dennyroy.ledger_service.web.NotFoundException;

@Service
public class AccountService {

    static final int RECENT_ENTRIES_LIMIT = 20;

    private final AccountRepository accounts;
    private final LedgerEntryRepository entries;
    private final FieldEncryptor encryptor;
    private final AuditLog audit;
    private final SendingLimits limits;

    public AccountService(AccountRepository accounts, LedgerEntryRepository entries, FieldEncryptor encryptor,
            AuditLog audit, SendingLimits limits) {
        this.accounts = accounts;
        this.entries = entries;
        this.encryptor = encryptor;
        this.audit = audit;
        this.limits = limits;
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
     * is encrypted before it's written (Step 26). The audit entry (Step 27)
     * is written last, in the same transaction. It never contains the
     * account number, only whether there is one.
     * Step 30: the account's own sending limits, if any, must be below the
     * service's (400 otherwise).
     */
    @Transactional
    public long create(String ownerClient, CreateAccountRequest request) {
        limits.checkRequested(request.dailySendLimit(), request.paymentsPerMinute());
        long id = accounts.insert(ownerClient, request.openingBalance(), request.dailySendLimit(),
                request.paymentsPerMinute());
        if (request.accountNumber() != null) {
            accounts.setAccountNumberEnc(id, encryptor.encrypt(request.accountNumber(), accountNumberContext(id)));
        }
        if (request.openingBalance() > 0) {
            entries.insertOpeningBalance(id, request.openingBalance());
        }
        // The account's own limits are recorded only if it set any.
        String details = "openingBalance=" + request.openingBalance()
                + " accountNumber=" + (request.accountNumber() != null)
                + (request.dailySendLimit() == null ? "" : " dailySendLimit=" + request.dailySendLimit())
                + (request.paymentsPerMinute() == null ? "" : " paymentsPerMinute=" + request.paymentsPerMinute());
        audit.append(ownerClient, AuditLog.ACCOUNT_OPENED, "account:" + id, details);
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
        return AccountResponse.from(account, accountNumber, limits.dailyFor(account), limits.perMinuteFor(account),
                entries.findRecentByAccount(id, RECENT_ENTRIES_LIMIT));
    }
}
