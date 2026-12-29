package com.dennyroy.ledger_service.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.dennyroy.ledger_service.IntegrationTestSupport;
import com.dennyroy.ledger_service.LedgerInvariants;

/**
 * Step 18: payments are correct under concurrency. Each test fires 1,000
 * payments from 50 threads at once, over real HTTP, and checks the exact
 * outcome. Against v1 (plain reads + absolute writes) both tests fail: the
 * first loses updates and overspends, the second deadlocks.
 */
class PaymentConcurrencyTests extends IntegrationTestSupport {

    private static final int PAYMENTS = 1_000;
    private static final int THREADS = 50;

    @Autowired
    LedgerInvariants invariants;

    /** One payment to send: (from, to, amount). */
    private record Send(long from, long to, long amount) {}

    /**
     * Sends {@code PAYMENTS} payments from {@code THREADS} threads, all released
     * at the same moment, and returns how many got each HTTP status.
     */
    private Map<Integer, Integer> fireConcurrently(IntFunction<Send> paymentNumber) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(THREADS)) {
            for (int i = 0; i < PAYMENTS; i++) {
                Send send = paymentNumber.apply(i);
                String requestId = "conc-" + System.nanoTime() + "-" + i;
                results.add(pool.submit(() -> {
                    start.await();
                    var body = new HashMap<String, Object>();
                    body.put("requestId", requestId);
                    body.put("fromAccountId", send.from());
                    body.put("toAccountId", send.to());
                    body.put("amount", send.amount());
                    return post("/payments", body).getStatusCode().value();
                }));
            }
            start.countDown();
        }
        Map<Integer, Integer> statuses = new HashMap<>();
        for (Future<Integer> result : results) {
            statuses.merge(result.get(), 1, Integer::sum);
        }
        return statuses;
    }

    @Test
    void thousandConcurrentPaymentsFromOneHotAccount() throws Exception {
        // The hot account can afford exactly 600 of the 1,000 payments of 100.
        long hot = createAccount("hot", 60_000);
        long[] receivers = new long[10];
        for (int i = 0; i < receivers.length; i++) {
            receivers[i] = createAccount("receiver-" + i, 0);
        }

        var statuses = fireConcurrently(i -> new Send(hot, receivers[i % receivers.length], 100));

        // Exactly 600 succeed and 400 are refused for insufficient funds.
        // Nothing else: a deadlock or a constraint violation would be a 500.
        assertThat(statuses).containsOnlyKeys(201, 422);
        assertThat(statuses.get(201)).isEqualTo(600);
        assertThat(statuses.get(422)).isEqualTo(400);

        // Exact balances: the hot account is drained to 0, never below, and
        // every cent it sent arrived.
        assertThat(balanceOf(hot)).isZero();
        long received = 0;
        for (long r : receivers) {
            received += balanceOf(r);
        }
        assertThat(received).isEqualTo(60_000);
        assertThat(invariants.violations()).isEmpty();
    }

    @Test
    void oppositeDirectionPaymentsDoNotDeadlock() throws Exception {
        // A→B and B→A at the same time: in v1 each locked its sender's row
        // first, so the two could wait on each other forever (PostgreSQL then
        // kills one after 1 s with "deadlock detected", a 500).
        long a = createAccount("a", 100_000);
        long b = createAccount("b", 100_000);

        var statuses = fireConcurrently(i -> i % 2 == 0 ? new Send(a, b, 7) : new Send(b, a, 7));

        // Every payment succeeds: no deadlock errors.
        assertThat(statuses).containsExactly(Map.entry(201, PAYMENTS));
        // 500 each way, so both end where they started.
        assertThat(balanceOf(a)).isEqualTo(100_000);
        assertThat(balanceOf(b)).isEqualTo(100_000);
        assertThat(invariants.violations()).isEmpty();
    }
}
