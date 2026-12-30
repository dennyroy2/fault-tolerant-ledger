# Step 32 load test

- `bench.csv`: both scenarios (spread, hot account), 1 to 256 clients, pool 10.
- `../step32-pool40/bench.csv`: spread with a 40-connection pool (`LEDGER_DB_POOL_SIZE=40`).
- `../step32-no-audit/bench.csv`: spread with `experiment-no-audit.patch` applied,
  i.e. without the audit-chain append. **Measurement only; never commit it.**
  To repeat: `git apply harness/results/step32-bench/experiment-no-audit.patch`,
  `docker compose --profile apps up -d --build ledger-service`, run the bench,
  then `git checkout ledger-service/src/main/java/com/dennyroy/ledger_service/payment/PaymentService.java`
  and rebuild.

Columns: `throughput_per_s` is 201s per second in the measured window;
`p50_ms`/`p99_ms` are client-side; `ledger_cpu_pct`/`postgres_cpu_pct` are
`docker stats` (100 = one core); `client_cpu_cores` is the load generator;
`pool_active`/`pool_pending` are Hikari's; `pg_waits` is the mean number of
active PostgreSQL sessions per wait event. Write-up: the README's
"Load test and the bottleneck" section and D28.
