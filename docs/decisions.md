# Decisions log

Each entry: what was chosen, what was rejected, and why. Newest decisions go at
the bottom. When a decision is reversed, don't delete it. Add a new entry that
supersedes it and say what changed.

Status values: **Decided**, **Open** (must be settled before the step noted),
**Superseded**.

---

## D1. Java 21 (LTS)

- **Status:** Decided (Phase 0, Step 1)
- **Chosen:** Java 21, Eclipse Temurin distribution.
- **Rejected:** Java 25 (newer LTS); Java 17.
- **Why:** 21 is the LTS most widely run in production banking/enterprise
  backends today, has records, pattern matching and virtual threads, and is
  fully supported by Spring Boot 4. 25 would work, but 21 has the widest
  ecosystem and CI-image support. 17 lacks virtual threads and is older than
  this project needs.

## D2. Maven over Gradle

- **Status:** Decided (Phase 0, Step 1)
- **Chosen:** Maven, run through the Maven Wrapper (`./mvnw`).
- **Rejected:** Gradle (Groovy or Kotlin DSL).
- **Why:** Maven's fixed lifecycle (`test`, `verify`, `package`) is predictable
  and is the default in most Java backend shops. Gradle is faster on large
  multi-module builds and more flexible, but neither advantage matters at this
  size. The wrapper pins the Maven version, so every machine and CI runner
  builds the same way without a local Maven install.

## D3. Spring JDBC (`JdbcClient`) over JPA/Hibernate

- **Status:** Decided (Phase 0, Step 1)
- **Chosen:** `spring-boot-starter-jdbc` with hand-written SQL.
- **Rejected:** Spring Data JPA (Hibernate).
- **Why:** The core of this project is controlling exactly which rows are read,
  locked and written in each transaction (`SELECT ... FOR UPDATE`, conditional
  `UPDATE ... WHERE balance >= ?`, the outbox insert). JPA hides query timing
  behind flushes, dirty checking and its first-level cache, which makes v1 race
  conditions harder to explain and v2 locking harder to verify. The cost is
  writing row mappers by hand, which is small for four or five tables.

## D4. YAML for application configuration

- **Status:** Decided (Phase 0, Step 1)
- **Chosen:** `application.yaml`.
- **Rejected:** `application.properties`.
- **Why:** The config is deeply nested (datasource, kafka, management, later
  security) and YAML shows that nesting by indentation instead of repeating
  long prefixes. Downside: whitespace-sensitive (spaces only). Easy to reverse.

## D5. Repository layout: one folder per deployable

- **Status:** Decided (Phase 0, Step 1)
- **Chosen:** `ledger-service/`, later `notification-service/` and `harness/`,
  each self-contained; `docker-compose.yml` and CI at the repo root.
- **Rejected:** Single app at the repo root; Maven multi-module parent POM.
- **Why:** The ledger and notification service are separate processes with
  separate databases/tables in spirit, and the harness is a different language.
  Independent folders keep each buildable on its own. A multi-module parent can
  be added later if the services start sharing code (e.g. event classes).

## D6. Local infrastructure: Docker Compose, PostgreSQL 17, Kafka 4.1 in KRaft mode

- **Status:** Decided (Phase 0, Step 2)
- **Chosen:** `postgres:17` and the official `apache/kafka:4.1.0` image,
  single-node KRaft (combined broker and controller, no ZooKeeper). Image tags
  pinned; the same tags are used by Testcontainers.
- **Rejected:** `latest` tags; ZooKeeper-based Kafka; Bitnami/Confluent images.
- **Why:** Pinned tags make every run reproducible, which matters when a failing
  harness run must be replayed. ZooKeeper is removed in Kafka 4.x. The official
  image runs a working single-node KRaft broker with almost no config.

## D7. Schema changes only through Flyway migrations

- **Status:** Decided (Phase 0, Step 3)
- **Chosen:** Flyway, SQL migrations in `src/main/resources/db/migration`,
  applied automatically on startup. Applied migrations are never edited. Every
  change is a new `V<n>__*.sql`.
- **Rejected:** Hand-run SQL; Liquibase; `spring.sql.init` scripts.
- **Why:** Every environment (laptop, Testcontainers, CI, AWS) builds the same
  schema through the same ordered steps, and `flyway_schema_history` records
  what ran. Flyway's checksum check stops anyone from silently rewriting
  history. Liquibase is more powerful (XML/YAML changelogs, rollbacks), but
  plain SQL keeps the locking-related DDL readable.

## D8. Integration tests use real containers (Testcontainers), not mocks or H2

- **Status:** Decided (Phase 0, Step 5)
- **Chosen:** Testcontainers with `@ServiceConnection` for PostgreSQL and Kafka.
- **Rejected:** H2 in-memory database; embedded/mock Kafka.
- **Why:** Row locking, isolation levels and constraint behaviour differ between
  H2 and PostgreSQL, and the whole project is about those details. A test that
  passes on H2 proves nothing about production.

## D9. Money as integer minor units (`BIGINT` cents)

- **Status:** Decided (Phase 0, Step 7; applied in Step 8)
- **Chosen:** Amounts and balances stored as `BIGINT` cents in PostgreSQL and
  `long` in Java. Single currency for now.
- **Rejected:** `double`/`float`; `NUMERIC`/`BigDecimal`.
- **Why:** Binary floating point can't represent 0.10 exactly, so sums drift
  and conservation checks fail for reasons that have nothing to do with the
  ledger logic. `NUMERIC`/`BigDecimal` is exact too, but integer cents are
  simpler, faster, and make "sum of ledger lines = 0" an exact integer
  comparison. `long` cents hold far more than any realistic balance.
  Multi-currency would add a currency column and is out of scope.

## D10. Stored balance, updated with the ledger lines (resolves O1)

- **Status:** Decided (Phase 1, Step 8)
- **Chosen:** `accounts.balance` is stored and updated in the same database
  transaction that inserts the payment's ledger lines. `ledger_entries` remain
  the full history; invariant 4 checks the two always agree.
- **Rejected:** No stored balance, always computing `SUM(ledger_entries.amount)`.
- **Why:** Reading one row is O(1) instead of summing an ever-growing history,
  which is how real ledgers serve balance checks. It also gives v1 a real
  read-modify-write race on the balance row, which the harness must catch and
  Step 18 fixes with row locks. The cost is that the stored value *can* drift
  from history if the code is wrong. That's exactly what invariant 4 and the
  reconciliation job (Step 29) exist to detect.

## D11. Opening balances are single-sided OPENING_BALANCE ledger lines

- **Status:** Decided (Phase 1, Step 8)
- **Chosen:** Creating an account with an opening balance writes one
  `ledger_entries` row of kind `OPENING_BALANCE` with no payment. Payments
  write two `PAYMENT` rows that sum to zero.
- **Rejected:** (a) No ledger line for opening balances (breaks invariant 4
  immediately); (b) a system "funding" account that every opening balance is
  transferred from (fully double-entry, but every invariant query then has to
  special-case the system account and its negative balance).
- **Why:** Keeps invariant 4 (balance = sum of lines) true for every account
  from creation. Invariant 3 (lines sum to zero) is defined per *payment*, and
  invariant 1 (conservation) is "total balance = sum of opening balances",
  both easy for the harness to compute.

## D12. Phase 1 is deliberately naive

- **Status:** Decided (Phase 1)
- **Chosen:** v1 reads the sender's balance, checks it, and writes absolute new
  balances (read-modify-write, no row locks). Request IDs are accepted but not
  unique. The `PaymentCompleted` event is sent fire-and-forget *after* the
  database commit. The notification consumer has no duplicate check. There's
  no `CHECK (balance >= 0)` constraint.
- **Rejected:** Building the correct design up front.
- **Why:** The harness (Phase 2) needs real failures to catch, and the v1-vs-v2
  table is the headline result. What v1 *does* do right, because most people
  would: one transaction per payment, input validation, foreign keys,
  `amount > 0`.

## D13. PaymentCompleted events: JSON, keyed by payment ID, with a unique event ID (resolves O3)

- **Status:** Decided (Phase 1, Step 10)
- **Chosen:** Topic `payment-completed` (3 partitions). Message key = payment
  ID, value = JSON:
  `{eventId (UUID), paymentId, requestId, fromAccountId, toAccountId, amount, completedAt}`.
- **Rejected:** Avro/Protobuf with a schema registry; events without their own ID.
- **Why:** JSON is readable in logs and from the harness (Python) with no
  extra infrastructure. `eventId` is what the idempotent consumer will
  deduplicate on (Step 21); `paymentId` lets the harness match events to
  committed payments (invariant 6). Keying by payment ID keeps all events for a
  payment on one partition, so they're ordered. A schema registry is worth it
  with many producers and consumers, not with one of each.
- **Known v1 flaw (D12):** the event is sent fire-and-forget *after* the DB
  commit, so a crash in between loses it. Fixed by the outbox (Step 20).

## D14. Notification service owns a separate schema in the same PostgreSQL

- **Status:** Decided (Phase 1, Step 11)
- **Chosen:** `notification-service` stores its table in schema `notification`
  of the same PostgreSQL instance, with its own Flyway history
  (`notification.flyway_schema_history`). It never reads the ledger's tables;
  the only link between the services is the Kafka event.
- **Rejected:** (a) Tables in the ledger's `public` schema (services coupled
  through the database); (b) a separate database or container (more
  infrastructure, and the Postgres init script only runs on an empty volume).
- **Why:** Keeps the ownership boundary of a real microservice (separate data,
  separate migrations) with zero extra infrastructure. The harness can still
  check invariant 7 with one connection. Splitting into a separate database
  later is just a connection-string change.

## D15. Balance concurrency: row locks in ascending account-id order, plus CHECK (balance >= 0)

- **Status:** Decided (Phase 3, Step 18). Supersedes the balance part of D12.
- **Chosen:** Inside the payment transaction, `SELECT ... FOR UPDATE` both
  accounts, **lower id first**, then check funds, then update with relative
  writes (`SET balance = balance + :delta`). Migration V3 adds
  `CHECK (balance >= 0)` as a database-level safety net.
- **Rejected:** (a) A single conditional update
  (`UPDATE ... SET balance = balance - :amt WHERE id = :id AND balance >= :amt`,
  then check the row count). It's one statement fewer, but it still needs the
  same fixed lock order for the credit side, and the check is hidden inside a
  row count. (b) `SERIALIZABLE` isolation. It's correct, but conflicting
  payments fail with serialization errors that the service would have to retry,
  and under a hot account most of them would.
  (c) Optimistic locking with a version column, which has the same retry problem.
- **Why:** The funds check and the write happen while the sender's row is
  locked, so no other payment can change that balance in between (fixes F1
  and F2). One global lock order means two payments can never each hold a row
  the other needs (fixes F6). Plain `FOR UPDATE` keeps the read → check →
  write shape of the code, so the fix is easy to see in a diff. The cost is that
  payments touching the same account run one after another. That's the
  "hot account" limit Phase 5 measures.

## D16. Idempotency keys: per client, stored result, claimed first in the payment transaction (resolves O2)

- **Status:** Decided (Phase 3, Step 19). Supersedes the request-id part of D12.
- **Chosen:**
  - **Scope:** `(client_id, request_id)` is unique. The client is identified by
    an `X-Client-Id` header, which Phase 4's authentication will replace.
    `requestId` and `X-Client-Id` are both required.
  - **Storage:** an `idempotency_keys` table (V4) holds the key, the request's
    parameters, and the result. A `COMPLETED` result points at the payment.
    An `INSUFFICIENT_FUNDS` result keeps the balance that was seen.
  - **Flow:** the first statement of the payment transaction is
    `INSERT ... ON CONFLICT DO NOTHING` on the key. If it inserts, this request
    owns the key, makes the payment, and records the result in the same
    transaction. If it conflicts, the stored result is returned (a 201 with the
    same body, or the same 422), with `Idempotent-Replayed: true`. No money
    moves and no event is published.
  - **Same key, different payment** (other accounts or amount): 422
    `idempotency-key-reused`.
  - **Failures that roll back** (unknown account, crash before commit) leave
    no key, so the retry runs for real.
- **Rejected:**
  - (a) Globally unique request IDs: two unrelated clients both sending `r1`
    would collide.
  - (b) A plain `UNIQUE` constraint on `payments.request_id`, catching the
    violation: a repeat would get an error instead of the original response,
    and refusals (422) couldn't be stored at all.
  - (c) Checking for the key with a `SELECT` before inserting: two identical
    requests can both see "not there" and both pay. The unique index wait is
    what serialises them.
  - (d) A separate "in progress" status committed before the payment: needed
    only when the work spans several transactions or systems, which this
    doesn't (yet).
- **Why:** The key and the money movement are committed atomically, so there's
  no window where one exists without the other. A crash before commit loses
  both, and the retry pays. A crash after commit keeps both, and the retry gets
  the stored answer. That covers all three causes of F3: duplicate sends,
  retries after a crash ate the response, and retries after a client timeout.
- **Cost:** one extra row per payment, and keys are kept forever for now.
  Real APIs expire them after about 24 h. That's a later cleanup job.

## D17. Events via a transactional outbox, relayed in-process by polling

- **Status:** Decided (Phase 3, Step 20). Supersedes the publishing part of D12/D13.
- **Chosen:**
  - **Writing:** the payment transaction inserts its `PaymentCompleted` event
    into an `outbox` table (V5), so the event commits with the payment or not
    at all. The request thread never talks to Kafka.
  - **Relaying:** `OutboxRelay`, a `@Scheduled` task inside the ledger service,
    runs every 50 ms. In one transaction it locks up to 500 unpublished rows
    (`FOR UPDATE SKIP LOCKED`), sends them, waits for Kafka to acknowledge
    every one (`acks=all`, idempotent producer), then sets `published_at`.
    Any failure rolls back and the rows are retried on the next tick.
  - **Event IDs:** the `eventId` is fixed when the row is written, so every
    resend of an event carries the same ID.
- **Rejected:**
  - (a) Kafka transactions spanning the database and Kafka: Kafka can't
    join a PostgreSQL transaction (no two-phase commit), so a crash can still
    commit one and not the other.
  - (b) Publishing before the database commit: a rollback after a successful
    send produces phantom events, which v1 never had.
  - (c) Change data capture (Debezium reading the WAL): the most efficient
    relay, but it adds Kafka Connect and replication-slot setup that this
    project doesn't need. Easy to swap in later, because the outbox table is
    the contract.
  - (d) A separate relay process: it would need its own deployment and
    health checks, for no difference in guarantees.
- **Why:** It removes the window between "payment committed" and "event
  durable" that lost 134 events in v1 (F4). Delivery becomes
  **at-least-once**: a crash after Kafka's ack but before `published_at`
  commits sends the event again, with the same `eventId`. The consumer
  deduplicates those in Step 21. Polling adds up to about 50 ms of latency,
  and the partial index keeps the poll cheap however large the table grows.
- **Cost:** published rows accumulate. A cleanup job that deletes old
  published rows comes later.

## D18. Idempotent consumer: processed_events marker in the same transaction as the side effect

- **Status:** Decided (Phase 3, Step 21). Supersedes the consumer part of D12.
- **Chosen:** `notification.processed_events (event_id PRIMARY KEY)` (V2 of
  notification-service). For each event, one transaction does
  `INSERT ... ON CONFLICT DO NOTHING` on the event id and writes the
  notification only if the insert went through. The Kafka offset is still
  committed after the listener returns.
- **Rejected:**
  - (a) `UNIQUE (event_id)` on `notifications`: it works for this one table,
    but a consumer with several side effects, or one that isn't a row, needs
    a separate marker anyway.
  - (b) Kafka exactly-once (transactional consume-transform-produce): it only
    covers writes *to Kafka*, not to PostgreSQL.
  - (c) Committing the offset before handling (at-most-once): it trades
    duplicates for lost notifications.
  - (d) Deduplicating on `paymentId`: it works today (one event per payment),
    but it would wrongly drop a future second event type for the same payment.
    `eventId` is the identity of a message (D13).
- **Why:** With the outbox (D17) delivery is at-least-once from both ends: the
  producer can resend and Kafka can redeliver. Making the *effect* idempotent
  is what turns that into exactly-once *processing*. The marker and the
  notification commit together, so there's no state where one exists without
  the other.
- **Cost:** one small row per event, kept forever for now. Markers older than
  the topic's retention can't be redelivered and could be deleted.

## D19. Invariant 6 counts distinct events (eventIds), not deliveries

- **Status:** Decided (Phase 3, after Step 20's harness run). Refines the
  roadmap's wording of invariant 6.
- **Was:** "Every committed payment has exactly one event delivered to Kafka",
  checked by counting *copies* on the topic.
- **Now:** "Every committed payment has exactly one event (one `eventId`) on
  Kafka, and no event exists for a payment that never committed." The checker
  reports a violation for a lost event, a phantom event, or two *different*
  eventIds for one payment. Extra copies of the *same* eventId are reported as
  `duplicate_deliveries`, in every results table, but don't count as a
  violation.
- **Rejected:** keeping the copy-count definition. It contradicts the design
  the roadmap itself prescribes (Step 21: "the relay can publish an event
  twice"), so invariant 6 could never reach zero under crashes.
- **Why:** Kafka and PostgreSQL can't commit atomically together, so after a
  crash between Kafka's ack and the outbox row being marked sent, either the
  event is resent (at-least-once) or it's lost (at-most-once). Losing it is
  F4, the bug Step 20 fixed, so a resend is the correct outcome. A resent copy
  is the same message (same eventId), and the consumer drops it (D18).
  Invariant 7 is the end-to-end check that it did. Two *different* eventIds
  for one payment would mean the ledger created the event twice, which no
  consumer could detect, so that stays a violation.
- **Evidence when this was decided:** Step 20's isolated runs had 51 extra
  copies in 2 runs, on consecutive payment ids (one resent batch). A sample
  of 11,223 payments had 0 payments with more than one distinct eventId.
- **Effect on earlier results:** none retroactively. v1 through Step 21 were
  measured with the strict definition, and their CSVs are unchanged.
  *Correction:* when this entry was first written, all Step 21 runs so far
  had 0 copies. Two later isolated runs (seeds 204 and 207) had 32 and 43
  extra copies, flagged under the strict definition. Their Kafka data was
  reset before the new checker existed, so the eventIds can't be rechecked
  directly. But both runs had **0 duplicate notifications**, and the consumer
  only drops a copy whose eventId it has already recorded, so every copy
  reused an existing eventId. Under this definition those runs are clean.
  Runs from Step 22 on record `duplicate_deliveries` and
  `conflicting_events` directly.

---

## D20. OAuth2 client credentials via Keycloak; the caller's identity comes from the token

- **Status:** Decided (Phase 4, Step 24).
- **Decision:** Keycloak (realm `ledger`, imported from
  `keycloak/ledger-realm.json`) issues JWT access tokens through the
  client-credentials flow to three clients: `payment-client`
  (`payments:write`, `accounts:read`), `dashboard` (`accounts:read`) and
  `harness` (all three scopes). The ledger is a Spring Security resource
  server:
  - It checks the signature against Keycloak's JWKS, plus `exp`/`nbf` (60 s
    skew), `iss = http://localhost:8180/realms/ledger` and
    `aud ∋ ledger-service`.
  - `POST /payments` needs `payments:write`, `POST /accounts` needs
    `accounts:write`, `GET /accounts/{id}` needs `accounts:read`, and
    `/actuator/health` is public. Everything else is denied.
  - A missing or untrusted token gets 401; a valid token without the scope
    gets 403.
- **The client id now comes from the token's `azp` claim.** Before this it
  came from the `X-Client-Id` header (D16), and that header is now ignored.
  With the header, a caller could put anyone's id in it and replay or block
  that client's idempotency keys. The token's `azp` is signed by Keycloak,
  so it can't be forged.
- **A third scope, `accounts:write`.** The roadmap names only
  `payments:write` and `accounts:read`. Opening an account (with an opening
  balance) creates money, so it gets its own scope rather than riding on
  either of those. Only the harness has it.
- **Audience check.** Every client gets an audience mapper adding
  `ledger-service`. Without it, a token Keycloak issued for some other
  service in the same realm would be accepted here.
- **Fixed issuer, internal JWKS.** Keycloak runs with
  `KC_HOSTNAME=http://localhost:8180`, so every token says the same `iss`
  whether it was requested from the host or from a container. The ledger
  fetches keys from `keycloak:8080` inside Compose. Because `jwk-set-uri` is
  set, there's no discovery call at startup: the ledger starts, and restarts
  after a SIGKILL, even while Keycloak is down. Keys are fetched on the first
  request and then cached.
- **The harness** shares one OAuth2 client (`harness`) across all its
  simulated clients. Their request ids are unique per simulated client, so
  idempotency keys still can't collide. `harness/auth.py` refreshes the token
  30 s before it expires and retries once with a new token on a 401.
  Keycloak is never killed by the fault injector: the harness tests the
  ledger's crash safety, not the identity provider's availability.
- **Tests** don't run Keycloak. `TestTokens` mints Keycloak-shaped tokens
  with a key generated per run, and `TestSecurityConfiguration` swaps in a
  decoder that trusts that key, using the same issuer, audience and expiry
  checks as production. `ApiSecurityTests` covers each rejection: no token,
  malformed, expired, untrusted key, other issuer, other audience, edited
  payload, and wrong scope. The real Keycloak wiring is exercised end to end
  by the harness, every night in CI.
- **Secrets:** the realm file contains dev-only client secrets
  (`<client>-dev-secret`) and the admin login is `admin`/`admin`, so
  `docker compose up` works with no setup. They protect nothing but a local
  stack. A real deployment generates secrets, or uses private-key JWT
  client authentication, and keeps them out of the repo
  (`keycloak/README.md`).
- **Rejected:**
  - *Keep `X-Client-Id` next to the token.* That would leave two sources of
    identity, and the header is the forgeable one.
  - *Keycloak in Testcontainers for every test.* It adds about 10 s per test
    context and a second image to pull in CI, and it would only prove again
    what the harness already proves against the real thing.
  - *Discovery via `issuer-uri` alone.* It couples startup to Keycloak being
    up, and the issuer URL (localhost:8180) isn't reachable from inside a
    container.

---

## D21. Account ownership: the opener's client owns the account; only the owner reads or sends from it

- **Status:** Decided (Phase 4, Step 25).
- **Decision:**
  - An account is owned by the OAuth2 client whose token opened it (the
    `azp` claim, D20), stored in `accounts.owner_client`. The `ownerClient`
    field the API used to take in the body is gone. If a client sends it
    anyway it's ignored, so nobody can open an account in someone else's name.
  - `GET /accounts/{id}`: only the owner may read it.
  - `POST /payments`: the caller must own the **sending** account. The
    receiving account can belong to anyone, since paying another client is
    the point of a payment.
  - Someone else's account gets **403** with an RFC 7807 body
    (`not-account-owner`, "Not your account"), with no balance or history.
    An account that doesn't exist is still **404**.
- **Where the payment check runs:** inside the payment transaction, right
  after the two row locks (D15) and before the funds check. It throws, so the
  transaction rolls back and nothing moves. The idempotency key claimed at the
  start is released too, as with a 404: a request that was never allowed
  isn't an outcome worth replaying, and the client can reuse the id for a
  corrected request.
- **Consequences:**
  - The harness's accounts all belong to the `harness` client, which all
    its simulated clients share (D20), so they can still send from any
    account.
  - The `dashboard` client (`accounts:read`) can now only read accounts it
    owns. Reading other clients' accounts would need its own explicit scope
    (e.g. `accounts:read-all`). That isn't added until something needs it.
- **Rejected:**
  - *404 for someone else's account*, which would hide that the id exists.
    It leaks less, but the roadmap specifies 403, and account ids aren't
    secret here: they appear in every payment and event. Worth revisiting if
    ids ever become guessable identifiers of real people.
  - *Keep `ownerClient` in the body and check it equals the caller.* That
    leaves two sources for one fact, and only one of them can be trusted.
  - *Check ownership in the controller before the transaction.* That needs
    an extra read of the account outside the lock, and it could disagree with
    what the transaction then sees. The check belongs with the row it's about.

---

## D22. Encryption at rest: AES-256-GCM per field, key from the environment, bound to its row

- **Status:** Decided (Phase 4, Step 26).
- **Decision:** Accounts get an optional `accountNumber` (8–34 upper-case
  letters and digits, e.g. an IBAN without spaces). The ledger encrypts it in
  the application before it's written (`FieldEncryptor`) and stores only the
  result, in `accounts.account_number_enc BYTEA` (V6). The owner's
  `GET /accounts/{id}` decrypts it and returns the plaintext. Nobody else
  gets past the ownership check (D21), and it's decrypted only after that
  check.
- **Format:** AES-256-GCM, a fresh 96-bit random nonce per value, 128-bit tag.
  Stored as `key version (1 byte) | nonce (12) | ciphertext | tag (16)`, so
  a value is 29 bytes longer than its plaintext. The version byte is `1`;
  it's there so a later key rotation can tell old and new values apart
  without guessing.
- **Bound to its row.** The GCM associated data is
  `accounts.account_number:<id>`. A ciphertext copied onto another account,
  by someone with write access to the database but not the key, fails to
  decrypt there. It doesn't show the wrong person's number. This is also why
  the number is written by an `UPDATE` after the `INSERT` (the id exists only
  then), in the same transaction.
- **Key:** 32 random bytes, base64, from the `LEDGER_ENCRYPTION_KEY`
  environment variable (`ledger.encryption.key`). There's no default anywhere.
  The service refuses to start without a valid key, rather than storing
  numbers unencrypted, and the error never echoes the value it was given.
  - Locally the key is in `.env` (gitignored; `.env.example` shows the
    format), which Docker Compose reads.
  - The nightly CI job generates a throwaway key per run.
  - Tests generate a random key at startup.
  - CI's `no encryption key in the repo` job
    (`scripts/check-no-committed-key.sh`) fails if a tracked file sets the
    key to a literal value, or if a `.env` file is tracked.
- **Decryption failures** (altered bytes, wrong row, wrong key) return a
  **500** problem `stored-data-unreadable` that says nothing about the data.
  The reason is logged. Wrong data is worse than an error.
- **Why in the application, not the database.** PostgreSQL's disk
  encryption, or `pgcrypto` with the key sent in SQL, protects against a
  stolen disk. It doesn't protect against someone who can query the
  database, read a backup, or read SQL logs: there the key or the plaintext
  passes through the database. With application-side encryption, the
  database, its backups, its WAL and its replicas only ever hold ciphertext.
- **Accepted limits:**
  - The key lives in the ledger's environment. Anyone who can read that
    (or the process memory) can decrypt. A real deployment would keep it in
    a KMS or Vault and use envelope encryption (a data key per record,
    wrapped by a master key), so the master key never leaves the KMS.
  - No rotation yet. Changing the key makes existing numbers unreadable (500
    on read). Rotation would add version 2, decrypt with the old key by
    version byte, and re-encrypt in the background.
  - Account numbers can't be searched or deduplicated in SQL, because equal
    numbers encrypt differently. If that's ever needed, add a separate keyed
    hash (HMAC) column for exact lookups.
- **Rejected:**
  - *AES-CBC or ECB.* Not authenticated. Altered bytes decrypt to garbage
    without an error, and ECB leaks equal blocks.
  - *A fixed or derived nonce.* Reusing a GCM nonce under one key breaks
    both confidentiality and integrity.
  - *A dev default key in `application.yaml`.* It would be "no key in the
    repo" in name only, and a default that works is a default that ships.

---

## D23. Audit log: an HMAC-SHA256 hash chain, appended in the change's own transaction

- **Status:** Decided (Phase 4, Step 27).
- **Decision:** a new table `audit_log` (V7). Each row has `seq`,
  `occurred_at`, `actor` (the token's client, D20), `action`, `subject` and
  `details`, plus `prev_hash` (the previous row's `hash`, or 32 zero bytes for
  seq 1) and its own `hash`. The hash is an **HMAC-SHA256** over a
  length-prefixed encoding of all of those fields and `prev_hash`. The
  verifier (`GET /audit/verification`, scope `audit:read`) walks the chain
  from seq 1 and reports every entry where it breaks:
  - `SEQUENCE_GAP`: seq doesn't follow on, so entries were removed;
  - `PREVIOUS_ENTRY_MISMATCH`: `prev_hash` isn't the previous entry's hash;
  - `CONTENT_CHANGED`: the fields don't produce the stored hash, so this
    entry was edited.

  An entry edited in place is reported at exactly that entry.
- **What's recorded:** `ACCOUNT_OPENED` (opening balance, and whether there
  is an account number, never the number itself, D22) and
  `PAYMENT_COMPLETED` (request id, from, to, amount). Replays, refusals,
  403s and 404s change nothing, so they record nothing.
- **Same transaction as the change.** The entry is the change's last write
  and commits or rolls back with it. There's no change without an entry, and
  no entry for a change that didn't happen, through any crash. After every
  crash run the harness checks that the chain is intact and that
  entries = accounts + payments.
- **One chain, no forks.** Appends take a transaction-level advisory lock
  (`pg_advisory_xact_lock`) held until commit, read the head, and insert
  `seq = head + 1`. The next appender gets the lock only after the previous
  one committed, so it always sees the real head.
  - Because the entry is the last write, the lock is held only for the
    insert and the commit.
  - The lock is always taken after the account row locks (D15), never
    before, so it can't form a deadlock cycle with them.
  - It does serialize commits. Measured with the harness (seed 9, 50
    clients, with kills) it made no visible difference: 2,250 requests
    against 1,936 before. It would become the ceiling at a few thousand
    payments per second.
- **Keyed (HMAC), not a plain SHA-256.** With a plain hash, anyone who can
  write to the database can edit an entry and recompute every hash after
  it, and the chain looks perfect. The HMAC key (`LEDGER_AUDIT_KEY`, handled
  like the encryption key in D22: environment only, refuses to start
  without it, a random one per test run, a throwaway one per nightly run)
  never reaches the database. A separate key from the encryption key, so
  each one can be rotated or revealed (e.g. to an auditor who only
  verifies) on its own.
- **Append-only in the database too.** A trigger rejects `UPDATE`, `DELETE`
  and `TRUNCATE` on `audit_log`. The table owner can switch the trigger off,
  and the tests do exactly that to tamper, which is the case the hash chain
  is for. The harness switches it off to reset between runs.
- **`details` is TEXT, not JSONB:** JSONB rewrites its input (key order,
  whitespace), and the hash covers exact bytes. Timestamps are hashed at
  microsecond precision, PostgreSQL's, so a row read back hashes the same.
- **Accepted limits:**
  - *Cutting off the newest entries.* Deleting the last N entries leaves a
    shorter chain that still verifies. The verifier returns `headSeq` and
    `headHash`; recording those somewhere the database admin can't write (a
    log service, a daily email, a public commit) turns that into a
    detectable break. Not built yet.
  - *Someone with the HMAC key* (i.e. the ledger's environment) can rewrite
    the chain. A real deployment would keep the key in a KMS or HSM and sign
    the head regularly.
  - The verifier walks the whole chain each time (in pages of 1,000). Fine
    at this size; a large log would verify from the last checkpointed head.
- **Rejected:**
  - *Writing the audit log asynchronously (e.g. from the outbox).* That
    avoids the lock, but leaves a window where a change exists without an
    entry, and needs a second mechanism to fill it.
  - *A plain SHA-256 chain*, as discussed above.
  - *Using the identity column as seq.* Identity values have gaps on
    rollback, and a gap then can't be told apart from a deletion.

---

## D24. Strict input: validate every field, parse JSON strictly, one error format

- **Status:** Decided (Phase 4, Step 28).
- **What was wrong before.** Each of these was reproduced against the
  running ledger before the change:
  - `"amount": 10.7` paid 10 cents, because Jackson truncates floats to
    integers by default;
  - `"amount": "5"` paid 5, because strings were coerced to numbers;
  - `{"amount":1,"amount":3}` paid 3, because the last duplicate key won;
  - an opening balance of `Long.MAX_VALUE` was accepted, and the next
    payment into that account would overflow the BIGINT;
  - a NUL byte in `requestId` reached PostgreSQL and came back as a 500, in
    Spring Boot's default error format rather than a problem response;
  - a 1 MB body was accepted;
  - validation errors didn't say which field failed, and 401/403 had empty
    bodies.
- **Decision:**
  - **Strict JSON** (`StrictJsonConfig`): duplicate keys, floats for integer
    fields, trailing content, and coercions in either direction (string to
    number, number or boolean to string) are all errors.
  - **Every field validated:**
    - `requestId`: 1 to 100 printable ASCII characters (no spaces, control
      characters or NUL).
    - Account ids: positive.
    - `amount`: positive, at most $100M.
    - `openingBalance`: 0 to $1B.
    - `accountNumber`: as before (D22).

    The limits live in `Limits` and are far enough below `Long.MAX_VALUE`
    that no reachable sum overflows.
  - **Body limit 16 KiB** (`ledger.http.max-body-bytes`), enforced by a
    filter that runs before Spring Security. A declared Content-Length over
    the limit is refused at once. A chunked body is counted as it's read.
    Both give **413**.
  - **One error format.** Every error is `application/problem+json` with a
    `type` under `https://ledger.example/problems/`:
    - validation errors are `validation-failed`, with an `errors` list of
      `{field, message}` and **no rejected values** (they could be huge, or
      an account number);
    - unreadable bodies are `malformed-request`, with a detail naming the
      field ("Field 'amount' must be a whole number"), never the parser's
      own message;
    - Spring's other errors (415, 405...) keep their status and get a type;
    - 401 and 403 now have a problem body too, and the RFC 6750
      `WWW-Authenticate` header is unchanged;
    - `/error` (Tomcat or filter errors) is replaced by a problem response
      with a generic detail;
    - anything unexpected is a generic 500 `internal-error`, logged in full
      server-side only.

    The `server.error.include-*` settings are pinned to never.
- **Unknown fields are still ignored**, not rejected. Rejecting them would
  break clients that send an extra field. The one that mattered,
  `ownerClient`, is covered by D21. Revisit if the API gets versioned.
- **Scanning:**
  - Dependabot: weekly version updates for Maven (both services), pip
    (harness), GitHub Actions, the Dockerfiles' base images and the Compose
    images. Minor and patch updates are grouped into one PR per ecosystem.
    Every PR runs the full CI.
  - CodeQL (`security-extended` queries) on Java, built with Maven, on
    Python and on the workflows themselves: on push and PR to main, and
    weekly.
  - Dependabot *security* alerts and updates are a repository setting
    (Settings > Code security), not part of the config file.
- **Rejected:**
  - *Reject unknown fields* (`FAIL_ON_UNKNOWN_PROPERTIES`), for the reason
    above.
  - *Return the rejected value in errors.* It's convenient, but it echoes
    whatever the caller sent, including secrets, into responses and logs.
  - *Rely on Tomcat's limits for body size.* They cover form posts, not JSON
    bodies.

---

## D25. Reconciliation: one read-only snapshot, every cross-check, report but never repair

- **Status:** Decided (Phase 5, Step 29).
- **Decision:** `ReconciliationJob` runs every 15 minutes
  (`ledger.reconciliation.cron`; `-` turns it off) and on
  `POST /reconciliation/runs`. Each run executes ten checks and stores the
  run and each mismatch in `reconciliation_runs` and
  `reconciliation_mismatches` (V8). `GET /reconciliation/runs/latest`
  returns the last one. Both endpoints need `audit:read`: the job reads
  everything and changes no money, which is the auditor's job.
- **The checks:**
  - `CONSERVATION`: the total of all balances equals the total of all
    opening balances.
  - `BALANCE_MISMATCH`: each stored balance equals the sum of its ledger
    lines.
  - `NEGATIVE_BALANCE`: no balance is below zero.
  - `UNBALANCED_PAYMENT`: each payment has exactly a -amount line on the
    sender and a +amount line on the receiver. This is stricter than
    "sums to zero": it also checks the accounts and the amount.
  - `MISSING_EVENT`, `DUPLICATE_EVENT`: each payment has exactly one outbox
    event.
  - `EVENT_MISMATCH`: the event's paymentId, requestId, accounts and amount
    equal the payment's.
  - `UNPUBLISHED_EVENT`: no event is still unpublished after
    `ledger.reconciliation.publish-grace` (5 min), which would mean a stuck
    relay or Kafka down.
  - `AUDIT_CHAIN_BROKEN`: the D23 verifier.
  - `MISSING_AUDIT_ENTRY`: each account and payment has its audit entry.
    This also catches the one deletion the hash chain can't see: the newest
    entry.
- **One snapshot.** All checks run in a single read-only REPEATABLE READ
  transaction. A payment commits its balances, lines, event and audit entry
  together, so in one snapshot it's either all there or not there at all.
  Payments committing during the run can't create false mismatches. A test
  reconciles ten times while eight threads make payments, and every run is
  clean. Without the snapshot, a balance read before a commit and its lines
  read after it would disagree.
- **"Published" means Kafka acknowledged it.** `published_at` is set only
  after Kafka's `acks=all` acknowledgement (D17), so the outbox is the
  ledger's record of what was published. The job doesn't read the Kafka
  topic itself: that's a full scan of a growing log on every run, and
  whether consumers got the event is their own concern (the harness checks
  that end to end, invariants 6 and 7).
- **Report, never repair.** A mismatch means something wrote outside the
  rules (a bug, a manual edit, a restored backup), and the right fix
  depends on which. Fixing it automatically could hide the cause, or make
  things worse. Mismatches are logged at ERROR with a count per check, for
  alerting. At most 1,000 per check are stored per run, and all are counted.
- **Not covered:** reading the notification service's tables. They're its
  own schema (D14), and the harness checks them end to end.
- **Rejected:**
  - *Reuse the test-only `LedgerInvariants`.* It's test code with fewer
    checks and no snapshot.
  - *Several small transactions, one per check.* Cheaper on locks (there
    are none; it's read-only anyway), but wrong under concurrent writes.

---

## D26. Sending limits: per account, rolling windows, checked under the sender's row lock

- **Status:** Decided (Phase 5, Step 30).
- **Decision:** two limits on money leaving an account. **Daily:** the
  amounts sent in any rolling 24 hours may not exceed
  `ledger.limits.daily-send-cents` (default 1,000,000 = $10,000.00).
  **Velocity:** at most `ledger.limits.payments-per-minute` (default 30)
  payments in any rolling 60 seconds. An account may be opened with its own
  `dailySendLimit` / `paymentsPerMinute` (V9 columns, NULL = the service
  limit), but only at or below the service's (400 otherwise); the
  effective limit is the smaller of the two, so lowering the service limit
  reaches every account at once. Receiving is never limited.
- **Where the check runs:** in the payment transaction, after both rows are
  locked and the owner is checked, before the balance check. Every payment
  out of an account takes that account's row lock (D15), so they pass the
  check one at a time: each sees every earlier payment committed, and the
  next waits until this one commits. That's why the limits hold under
  concurrency with no extra lock, counter table or retry loop. Tests fire
  200 simultaneous payments at a limit of 10 and get exactly 10.
- **Time:** the reference instant is `clock_timestamp()`, read once after
  the lock is granted, and the payment is stored with exactly that
  `created_at`. Using `now()` (transaction start) would let a payment that
  waited a long time for the lock be stamped earlier than ones that passed
  before it, and then a 60-second window could hold N+1 payments. With one
  instant taken under the lock, `created_at` per sender increases in lock
  order and every window holds at most N.
- **Rolling windows, not calendar days.** A calendar-day limit allows twice
  the limit around midnight (the limit at 23:59 and again at 00:01) and
  needs a time zone. A rolling 24 hours has neither problem. The query reads
  one sender's last 24 hours through the index
  `payments (from_account_id, created_at) INCLUDE (amount)`.
- **Responses:** daily → 422 `daily-limit-exceeded` (retrying soon won't
  help); velocity → 429 `velocity-limit-exceeded` with `Retry-After`, the
  seconds until the oldest payment in the minute leaves it. Both include the
  limit and how much is used; only the owner reaches the check (it comes
  after the D21 ownership check).
- **A refusal stores nothing.** It's thrown inside the transaction, so it
  rolls back and frees the idempotency key, unlike insufficient funds (D16),
  which is stored and replayed. A limit is about *when*, so the same
  request may be fine later, and a retry of it is then paid for real.
- **The Compose stack raises both limits** (to $1,000,000,000 and 1,000,000
  a minute) because the crash harness sends hundreds of payments a minute
  from each of its 10 accounts and must test crashes, not limits. Tests do
  the same service-wide and give their own accounts low limits.
- **Rejected:**
  - *A counter row per account (sent today, payments this minute).* Another
    write on every payment, and a counter needs a reset job or bucket logic;
    the payments table already holds the truth.
  - *An in-memory rate limiter (e.g. a token bucket in the service).* Not
    shared between instances, lost on every restart (the harness restarts
    the ledger constantly), and not in the same transaction as the money.
  - *`SERIALIZABLE` isolation instead of the lock.* It would also work, but
    it means retrying serialization failures, and the lock is already held.

---

## D27. Metrics: Micrometer meters behind a metrics:read scope, backlog read from the database

- **Status:** Decided (Phase 5, Step 31).
- **Decision:** Micrometer meters, exported in Prometheus format at
  `/actuator/prometheus` and as JSON at `/actuator/metrics`; both need the
  new `metrics:read` scope (a `monitoring` client has only that; the
  harness has it too). `/actuator/health` stays public, and no other
  actuator endpoint is exposed.
- **Payments:** one counter, `ledger.payments`, tagged `outcome`
  (`completed`, `replayed`, `rejected`, `failed`) and `reason`. Counted in
  the controller around the payment logic, so a refusal is counted by its
  exception type, the same thing that picks the HTTP status. Every
  combination is registered at start-up at 0, so a rate over a reason that
  hasn't happened yet is 0, not "no data". Requests refused before the
  payment logic (401, bad JSON, validation) are left to Spring's
  `http.server.requests`, which has them by status.
- **Latency:** `ledger.payment.latency` publishes p50/p95/p99 computed in
  the service over about the last 30 s (3 rotating buffers, 10 s each).
  That answers "what's p99 right now" from the endpoint alone, which is
  what the harness reads during a load run. Those values can't be averaged
  across instances, so `http.server.requests` also gets histogram buckets
  for Prometheus's `histogram_quantile`. One timer can't do both: given
  buckets, Micrometer's Prometheus registry writes a histogram and drops
  the in-service percentiles (found while testing).
- **Outbox backlog:** two gauges read from the database when scraped,
  `ledger.outbox.backlog` (unpublished rows) and `ledger.outbox.oldest.age`
  (seconds the oldest has waited), using the partial index on unpublished
  rows (V5). The database is the truth: a counter kept in memory would
  reset on every restart, and the harness restarts the ledger constantly.
  The age matters as much as the size: a burst makes a large but young
  backlog, a stuck relay makes an old one. If the database is unreachable
  the gauges report NaN (a gap), not 0.
- **Also:** `ledger.outbox.published` and `ledger.outbox.relay.failures`
  counters, and `ledger.reconciliation.mismatches`, the latest run's count
  (NaN until the first run): the metric to alert on for D25.
- **Every series carries `application=ledger-service`**, so the ledger's
  series are distinct from other services' in a shared Prometheus.
- **Rejected:**
  - *Public metrics.* They describe traffic and failures, which is
    information for an attacker. Prometheus can authenticate with OAuth2
    client credentials, so requiring a token costs nothing.
  - *A separate management port instead of a scope.* Also reasonable, but
    it moves the protection to network setup, which differs per
    deployment; a scope works the same everywhere.
  - *Counting the backlog in memory (incremented on enqueue, decremented on
    publish).* Wrong after any restart, and wrong across instances.

---

## D28. Load test: closed loop, evidence sampled per level; the ceiling is the audit chain lock

- **Status:** Decided (Phase 5, Step 32). Finding recorded, nothing changed.
- **Method:** `python -m harness bench` runs closed-loop clients (each sends
  its next payment when the last returns), spread over 8 processes so the
  generator isn't the limit; its CPU is recorded to prove that (never above
  3.6 cores for 8 processes). Concurrency doubles 1 → 256. Each level gets a 3 s
  warm-up and 12 s of measurement; each scenario starts on a reset stack and
  10 s of unmeasured load, because a just-started JVM measures slow (found
  when 1 client first showed less than half of 2 clients' rate). Latency is
  client-side, every 201 in the window; p99 is nearest-rank. Velocity and
  daily limits are the Compose stack's raised ones (D26).
- **Evidence per level,** in the CSV: `pg_stat_activity` wait events of active
  sessions sampled every 0.25 s (mean sessions per event), the Hikari pool
  (active and pending, from the Step 31 metrics), and `docker stats` CPU of
  the ledger and PostgreSQL.
- **Finding:** ceiling about 3,000 payments/s (spread) and 2,300/s (hot
  account). The limit is the D23 audit chain's `pg_advisory_xact_lock`. It
  serializes the last insert and the commit of every payment; it is the top
  wait from 16 clients on; neither CPU nor the pool is the limit (40
  connections: no gain, worse at 16 clients); removing the append
  (measurement-only patch, in the results folder) raises the ceiling 32%
  and moves the top wait to `LWLock:WALWrite`. For the hot account, the
  receiver's row lock (D15), held through that same serialized tail,
  dominates.
- **Not changed now.** 3,000/s is far above this project's needs, and the
  lock is what makes the chain a single, verifiable order (D23). Options if
  it ever matters, in order of cost:
  - one chain entry per *batch* of payments (a background appender reading
    committed payments, like the outbox relay), which takes the lock off
    the payment path, but an entry then lags its payment;
  - several chains (by account or by shard), each with its own lock, which
    means verifying several chains;
  - for hot accounts, credit through sub-accounts or a pending-credits table
    merged in batches, so receivers stop sharing one row lock.
- **Rejected:**
  - *Open-loop load (fixed arrival rate).* Better for latency under a given
    rate, but finding the ceiling is the question here, and a closed loop
    saturates it directly.
  - *A bigger default pool.* Measured: it doesn't raise the ceiling and can
    lower it.

---

## D29. AWS deployment: one EC2 instance, the same Compose stack, Caddy in front, one secret

- **Status:** Decided (Phase 6, Step 33).
- **Decision:** one Graviton instance (t4g.large, Amazon Linux 2023) runs the
  same `docker-compose.yml` as local dev, plus `deploy/docker-compose.prod.yml`.
  It's created by one CloudFormation template (`deploy/cloudformation.yaml`):
  security group, IAM role, Elastic IP, instance. Runbook and cost:
  `deploy/README.md`. About $55.50 a month on demand.
- **Why the same Compose stack:** the crash harness, the nightly CI run and
  the load test all ran against exactly this stack. A different production
  topology (RDS, MSK, ECS) would mean running something that was never
  crash-tested, at several times the cost. The roadmap step also asks for
  this.
- **Network:** the security group allows 80 and 443 only; there's no SSH,
  and shell access is SSM Session Manager. In the override every internal
  service has `ports: !reset []`, so even with a wrong security group only
  Caddy listens on the host. That's two independent locks, and CI checks the
  second one.
- **Caddy** terminates TLS (Let's Encrypt, renewed automatically) and is the
  only way in. It passes on Keycloak's token, key-set and discovery
  endpoints and 404s the rest, so the admin console is never public. The
  default host name is `<ip-with-dashes>.sslip.io` (a free DNS name that
  resolves to the embedded IP), so a certificate works with no domain; a
  real domain is one parameter (`PublicHost`).
- **Secrets:** one Secrets Manager secret (JSON) holds the two data keys
  (D22, D23), the database and Keycloak admin passwords, and all five client
  secrets. It's generated on the operator's machine and piped straight into
  `create-secret`. The instance role may read that one secret, nothing else.
  `start.sh` fetches it at every boot into `/run` (memory, root only).
  `secret-to-env.py` checks every value's shape first, so a bad secret stops
  the boot with a message naming only the field. Compose's `${X:?}` refuses
  to start without any of them.
- **Keycloak client secrets** are `${VAR:dev-default}` placeholders in the
  one realm file, so local dev keeps working unchanged and production gets
  real secrets; the committed `*-dev-secret` values are rejected there
  (tested).
- **Reboots:** a systemd unit runs `start.sh` at boot, and every container
  has `restart: unless-stopped`. Tested locally: a ledger whose JVM exits is
  restarted by Docker, and after stopping everything, `start.sh` brings the
  stack back with the data intact.
- **Hardening:** IMDSv2 only, with a hop limit of 1, so containers can't
  read the instance's credentials. The EBS volume is encrypted. Each
  container has a memory limit.
- **Deployed once for real** (30 Dec 2026, `deploy/EVIDENCE.md`): first boot in
  6 minutes, back 55 seconds after a reboot with the data intact, only 80 and
  443 reachable, a Let's Encrypt certificate, then torn down. It found two
  problems, both fixed: Free plan accounts refuse t4g instances, so the
  template also takes x86_64 types; and the public health endpoint showed
  component details, so production hides them.
- **Not done (known limitations in the runbook):** high availability,
  backups, Keycloak production mode, a registry instead of building on the
  instance.
- **Rejected:**
  - *Terraform.* It's equally good, but it's another tool to install, and
    CloudFormation needs only the AWS CLI.
  - *Secrets in EC2 user data or SSM parameters as plain strings.* User data
    is readable by anyone who can describe the instance.
  - *Opening 8080 and 8180 directly.* That means no TLS, an exposed admin
    console, and tokens and client secrets in clear text.

---

## D30. Dashboard: a React page behind a small server that holds the token

- **Status:** Decided (Phase 6, Step 34).
- **Decision:** a React + TypeScript page (Vite) served by a dependency-free
  Node server (`dashboard/server/server.mjs`). The server gets tokens for the
  `dashboard` client (client credentials) and forwards an allowlist of four
  `GET`s: recent payments, the latest reconciliation run, the Prometheus
  metrics (summarized server-side) and the committed harness results (read
  from `harness/results`).
- **Why a server at all (backend for frontend):** `dashboard` is a
  confidential client; its secret can't be shipped to a browser. The
  alternatives were a public client with the authorization-code flow (needs
  users and a login, which this service-to-service realm doesn't have), or
  putting a token in the page (anyone who opens it could replay it). With
  the server in between, the browser never holds a token and can only make
  the four calls on the list.
- **Scopes:** the client gets `audit:read` and `metrics:read` on top of
  `accounts:read`. `audit:read` is already the "read everything, change no
  money" scope (audit verification, reconciliation), so the new
  `GET /payments/recent` uses it rather than a new scope. It would also
  allow `POST /reconciliation/runs`; the server sends only `GET`s, so the
  dashboard can't. `accounts:read` stays owner-only (D21): the dashboard
  owns no accounts.
- **What `/payments/recent` returns:** ids, accounts, amount, status, time.
  Not the caller's `requestId`, and never a decrypted account number.
- **Not deployed:** it has its own Compose profile and binds to 127.0.0.1.
  It shows every account's payments, so on a server it would need a login in
  front (Caddy basic auth or an OIDC proxy) first.
- **Rejected:**
  - *Grafana.* It would chart the metrics with no code, but not the recent
    payments, the reconciliation report or the harness results without
    extra plugins, and the roadmap asks for a React page.
  - *A chart library.* The one chart is a single-series bar list; CSS does
    it in a few lines, without a dependency.

---

## Open decisions (settle before the step noted)

None right now.
