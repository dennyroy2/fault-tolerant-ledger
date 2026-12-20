# Crash-Proof Payment Ledger — Full Roadmap

A payment ledger service in Java/Spring Boot that moves money between accounts,
announces every payment over Kafka, and **proves** — with an automated
fault-injection harness — that it never loses, duplicates, or invents money,
even when it is killed mid-payment.

**Status:** Not started.

---

## The idea in one paragraph

Other systems call the ledger's REST API to move money ("move $50 from A to B,
request ID 7f3a"). The ledger checks the request, records it as double-entry
lines in PostgreSQL, and publishes a "payment completed" event to Kafka, where a
separate notification service picks it up. The headline feature is a **crash
harness**: it fires thousands of concurrent payments (including duplicates and
retries), kills the service at random moments, and afterwards checks a set of
rules that must always hold. Version 1 is built naively on purpose so the
harness catches it failing; version 2 fixes each failure, and the README shows
the before-and-after numbers.

## The invariants (the rules that must always hold)

Every phase works toward making these true under crashes and concurrency. Write
them down now; the harness checks exactly these.

1. **Conservation.** Total money across all accounts never changes (payments
   only move money, they never create or destroy it).
2. **Exactly-once payments.** Every payment the client was told succeeded exists
   exactly once. No acknowledged payment is missing; no request is applied twice.
3. **Balanced entries.** Every ledger transaction's lines sum to zero.
4. **Balances match history.** Every account's balance equals the sum of its
   ledger lines.
5. **No overdrafts.** No account balance ever goes below zero (or its limit).
6. **Events match payments.** Every committed payment has exactly one event
   delivered to Kafka; there are no events for payments that never committed.
7. **No duplicate side effects.** The notification service processes each
   payment exactly once, even if Kafka delivers an event twice.

---

## Phase 0 — The skeleton
*6–10 hours*

Prove every moving part connects before there's any logic in it. Debugging
Docker networking and a ledger bug at the same time is miserable.

**Step 1 — Create the Spring Boot project.**
- *Do:* Install a current Java LTS (21 or 25) and Maven. Generate a project with
  Spring Initializr (Web, Data JPA or JDBC, PostgreSQL driver, Actuator,
  Validation). Add a `/health` endpoint (Actuator gives you one).
- *Success:* `mvn spring-boot:run` starts the app and `curl localhost:8080/actuator/health`
  returns `UP`.

**Step 2 — Docker Compose with PostgreSQL and Kafka.**
- *Do:* Write a `docker-compose.yml` with PostgreSQL and Kafka (KRaft mode, no
  ZooKeeper). Point the app at the database.
- *Success:* `docker compose up` starts both; the app connects to PostgreSQL and
  its health check reports the database as `UP`.

**Step 3 — Database migrations.**
- *Do:* Add Flyway. Create an empty first migration.
- *Success:* Starting the app applies the migration; `flyway_schema_history`
  exists in the database. Schema changes from now on happen only through
  migration files.

**Step 4 — Send and receive one Kafka message.**
- *Do:* Add Spring for Apache Kafka. Publish a test message on startup and log
  it from a listener.
- *Success:* The log shows the message published and received.

**Step 5 — Integration test with Testcontainers.**
- *Do:* Write one test that starts real PostgreSQL and Kafka containers, runs the
  migrations, and checks the app context loads.
- *Success:* `mvn test` passes with real containers, not mocks.

**Step 6 — Continuous integration.**
- *Do:* GitHub Actions workflow that runs `mvn verify` on every push.
- *Success:* A green check mark on GitHub for every commit; a deliberately broken
  test turns it red.

**Step 7 — Start the decisions log.**
- *Do:* Create `docs/decisions.md`. Record the first decisions (Java version,
  Maven over Gradle, money representation — see "Decisions painful to reverse").
- *Success:* Each entry states the choice, the rejected alternative, and why.

**Phase test:** a fresh clone runs with `docker compose up`, tests pass in CI,
and a Kafka message makes a round trip.

---

## Phase 1 — The naive ledger (v1, deliberately flawed)
*10–15 hours*

Build the version most people would write first. It works on the happy path
and is wrong under crashes and concurrency. Do **not** fix the flaws yet —
Phase 2 needs something to catch, and the before/after comparison is the
headline of the project.

**Step 8 — Design the schema.**
- *Do:* Tables for `accounts` (id, owner client, balance), `payments` (id,
  from, to, amount, status, created_at), and `ledger_entries` (payment id,
  account id, signed amount). Store money as integer cents (`BIGINT`).
- *Success:* Migration applies cleanly; you can explain why there are two
  ledger lines per payment and why money isn't a floating-point number.

**Step 9 — Account endpoints.**
- *Do:* `POST /accounts` (create with an opening balance) and
  `GET /accounts/{id}` (balance and recent entries).
- *Success:* Create two accounts and read them back through the API;
  integration tests cover both endpoints and the "account not found" case.

**Step 10 — Naive payment endpoint.**
- *Do:* `POST /payments`. Read the sender's balance, check it covers the amount,
  write the new balances and the two ledger lines, then publish a
  `PaymentCompleted` event to Kafka **after** the database commit. Accept a
  request ID field but don't enforce uniqueness yet.
- *Success:* A single payment moves money correctly, writes two lines summing to
  zero, and produces one Kafka event. Insufficient-funds and invalid-amount
  requests are rejected with clear error responses.

**Step 11 — Notification service.**
- *Do:* A second Spring Boot application that consumes `PaymentCompleted` events
  and stores a row per notification it "sends" (its own small table).
- *Success:* Each payment produces one stored notification. This table is what
  lets the harness check invariant 7 later.

**Step 12 — Happy-path tests.**
- *Do:* Integration tests for single payments, insufficient funds, and
  payments between the same pair of accounts in both directions.
- *Success:* All pass in CI. The system looks correct — which is the point.

**Phase test:** under normal, one-at-a-time use, every invariant holds.

---

## Phase 2 — The crash harness (the headline)
*15–20 hours*

The tool that tries to break the ledger. This is the part almost no other
student project has. Write it as a separate program in `harness/` (Python is a
reasonable choice for test tooling that drives Docker; record the choice in the
decisions log).

**Step 13 — Invariant checker.**
- *Do:* A program that connects directly to PostgreSQL (and reads Kafka and the
  notification table) and checks invariants 1–7. For each failure it reports
  which invariant, which records, and by how much.
- *Success:* It passes on a clean database. When you manually corrupt data
  (edit a balance, delete a ledger line, insert a duplicate notification), it
  catches each one and names the right invariant.

**Step 14 — Load generator.**
- *Do:* Many concurrent clients sending payments between a pool of accounts.
  Some deliberately resend the same request ID; some retry after a timeout.
  Record every payment the API acknowledged.
- *Success:* It runs at a configurable concurrency (e.g. 50–200 clients) and
  writes a log of acknowledged payments the checker can compare against.

**Step 15 — Fault injector.**
- *Do:* While the load runs, kill the ledger container with `SIGKILL` at random
  intervals, then restart it. Make the random seed configurable so a failing run
  can be replayed.
- *Success:* The service is killed and restarted repeatedly during a run, and the
  same seed reproduces the same kill schedule.

**Step 16 — Run v1 and catalogue the failures.**
- *Do:* Run the full harness many times against v1. Save results to CSV: run
  number, seed, invariant violations, money created/destroyed, duplicates,
  missing events. For each type of failure, work out the root cause.
- *Success:* You have reproducible evidence of v1 losing or creating money,
  double-applying retried requests, and missing or phantom Kafka events — and a
  one-paragraph explanation of each cause.

**Step 17 — Write up the v1 results.**
- *Do:* A README section: the invariants, how the harness works, and the v1
  failure table.
- *Success:* Someone who has never seen the project understands what broke and
  why from the README alone.

**Phase test:** the harness reliably catches v1 failing, and any failing run can
be replayed from its seed.

---

## Phase 3 — Fix it (v2)
*15–20 hours*

Fix one failure type at a time and rerun the harness after each fix. This is
the "isolate one new thing at a time" rule — if you fix three things at once
and something still breaks, you won't know which fix didn't work.

**Step 18 — Concurrency control on balances.**
- *Do:* Replace read-then-write balance updates with row locks
  (`SELECT ... FOR UPDATE`) or a conditional update. Always lock the two
  accounts in a consistent order (e.g. lower ID first) so A→B and B→A payments
  can't deadlock.
- *Success:* A test firing 1,000 concurrent payments at one account ends with
  the exact expected balance, no overdraft, and no deadlock errors. Harness runs
  show conservation and overdraft violations gone.

**Step 19 — Idempotency keys.**
- *Do:* Make the request ID required and unique in the database. Store the
  result of each request; a repeated ID returns the stored result without moving
  money again. Handle two identical requests arriving at the same instant.
- *Success:* Resending the same request 100 times (sequentially and in
  parallel) moves the money once and returns the same response every time.
  Harness shows zero double-applied payments.

**Step 20 — Transactional outbox.**
- *Do:* Write the payment, its ledger lines, and an `outbox` row in **one**
  database transaction. A relay process reads unsent outbox rows, publishes them
  to Kafka, and marks them sent after Kafka confirms.
- *Success:* Killing the service between the database commit and the publish no
  longer loses events; the relay publishes them after restart. No event is ever
  published for a payment that didn't commit.

**Step 21 — Idempotent consumer.**
- *Do:* The relay can publish an event twice (crash after publishing, before
  marking it sent). Make the notification service record each processed event ID
  and skip repeats.
- *Success:* Injecting duplicate events produces exactly one notification per
  payment. Invariant 7 holds.

**Step 22 — Full v2 harness run.**
- *Do:* Run the harness at scale (thousands of crash runs) against v2. Produce
  the before-and-after table.
- *Success:* Zero violations of all seven invariants across every run. The
  README table shows v1's numbers next to v2's zeros.

**Step 23 — Nightly crash run in CI.**
- *Do:* A scheduled GitHub Actions job that runs a shorter harness session
  every night and fails if any invariant is violated.
- *Success:* The nightly job is green and its logs are publicly visible; a
  deliberately reintroduced bug turns it red.

> ### MINIMUM RESUME-VIABLE MILESTONE — end of step 23
>
> You can honestly write: *"Built a payment ledger in Java/Spring Boot with
> PostgreSQL and Kafka; a custom fault-injection harness exposed [$X] in balance
> errors and [N] duplicate charges in the initial design, eliminated to zero
> across [N] crash runs using row-level locking, idempotency keys, and the
> transactional outbox pattern."*
>
> Everything after this strengthens the bullet. Update your resume and apply as
> soon as you reach it.

---

## Phase 4 — Security and compliance
*12–18 hours*

Each security claim gets a test that proves it, so the claim lives in CI, not
only in the README.

**Step 24 — OAuth2 service-to-service authentication.**
- *Do:* Add Keycloak to Docker Compose. Register clients (payment client,
  read-only dashboard, harness) using the client-credentials flow. Configure the
  ledger as a Spring Security resource server that validates JWTs and checks
  scopes (`payments:write`, `accounts:read`).
- *Success:* Requests without a token, with an expired token, or with the wrong
  scope are rejected (401/403), each covered by a test.

**Step 25 — Account ownership.**
- *Do:* Each account belongs to a client. A client can only read or move money
  from its own accounts.
- *Success:* A test shows client A receiving 403 when it touches client B's
  account.

**Step 26 — Encryption at rest for sensitive fields.**
- *Do:* Add an account-number field encrypted with AES-GCM before it's stored.
  Load the key from an environment variable, never from source code.
- *Success:* A test reads the raw database row directly and asserts it contains
  ciphertext, then reads through the API and gets the plaintext back. No key
  appears anywhere in the repo.

**Step 27 — Tamper-evident audit log.**
- *Do:* An append-only `audit_log` table where each entry stores a hash of its
  contents plus the previous entry's hash. Write a verifier that walks the chain.
- *Success:* A test edits one old entry directly in the database; the verifier
  reports exactly which entry broke the chain.

**Step 28 — Input validation and error handling.**
- *Do:* Validate every request field; return consistent error responses
  (RFC 7807 "problem details" format). Turn on Dependabot and CodeQL.
- *Success:* Malformed, negative, oversized, and missing-field requests each get
  a clear 4xx response with no stack traces leaked. Dependency and code scanning
  run in CI.

**Phase test:** every security claim in the README links to a passing test.

---

## Phase 5 — Operations
*10–15 hours*

The work bank backend teams do after something ships: checking it, limiting it,
and measuring it.

**Step 29 — Reconciliation job.**
- *Do:* A scheduled job that checks balances against ledger lines and payments
  against published events, and records any mismatch.
- *Success:* It reports zero mismatches on healthy data and flags a mismatch you
  create manually.

**Step 30 — Business rules.**
- *Do:* A per-account daily sending limit and a velocity limit (e.g. no more
  than N payments per minute).
- *Success:* Tests show payments rejected when they exceed each limit, and the
  limits still hold under concurrent requests.

**Step 31 — Metrics.**
- *Do:* Expose metrics through Spring Boot Actuator and Micrometer: payment
  count, rejections by reason, latency (p50/p99), outbox backlog size.
- *Success:* You can read live p50/p99 latency and the outbox backlog from the
  metrics endpoint during a load run.

**Step 32 — Load test and find the bottleneck.**
- *Do:* Measure throughput and p99 latency as concurrency rises. Find what limits
  throughput (database locks, connection pool, CPU). Try the "hot account" case:
  one account receiving most of the payments.
- *Success:* A chart of throughput and p99 against concurrency, the measured
  ceiling, and a one-paragraph explanation of the bottleneck with evidence.

---

## Phase 6 — Ship it
*10–15 hours*

**Step 33 — Deploy to AWS.**
- *Do:* Run the stack on an EC2 instance with Docker Compose, secrets supplied
  through environment variables or AWS Secrets Manager. Lock down the security
  group to the ports you need.
- *Success:* The API is reachable at a public URL, survives a reboot of the
  instance, and you know its monthly cost.

**Step 34 — Dashboard (optional).**
- *Do:* A small React page using the read-only client: recent payments,
  rejection counts, reconciliation status, and harness results.
- *Success:* A screenshot and a short GIF for the README, and React is honestly
  listable on your resume.

**Step 35 — The README.**
- *Do:* One architecture diagram, how to run it in one command, the invariants,
  the v1 vs v2 table, the claim → evidence table (each claim linked to its test
  file and CI run), benchmark numbers, known limitations, and what you'd change
  at 100x the traffic.
- *Success:* An engineer who spends two minutes on the README knows what the
  project does, what's proven, and where the proof is.

**Step 36 — Update the resume.**
- *Do:* Fill in the real numbers in the bullets; add Java, Spring Boot,
  PostgreSQL, Kafka, JUnit, Testcontainers, GitHub Actions, OAuth2 to Technical
  Skills.
- *Success:* Every number on the resume traces back to a result in the repo.

> ### SECOND MILESTONE — end of Phase 6
>
> The bullets cover reliability, security, operations, and deployment, all with
> evidence in the repo.

---

## Decisions painful to reverse

Ranked by how much it hurts to change late. Decide these in Phase 0–1 and log them.

1. **Money representation.** Integer cents (`BIGINT`), never `double`/`float`.
   Floating point can't represent 0.10 exactly; changing this later touches every
   table, query, and test.
2. **Ledger lines as the source of truth.** Balances are either derived from
   ledger lines or cached in `accounts` and updated in the same transaction.
   Pick one and say so; it determines how locking works.
3. **The idempotency key scope.** Is a request ID unique per client or globally?
   It ends up in a unique constraint and in the API contract.
4. **Event format and IDs.** Every event carries a unique event ID and the
   payment ID. The idempotent consumer depends on it; changing it means
   re-handling every message type.
5. **One database for the ledger.** Keeps transactions simple. Splitting later
   (e.g. sharding hot accounts) is a known limitation to write up, not something
   to build now.

---

## Working principles

- **Build it wrong first, on purpose.** v1's failures are the evidence that v2's
  fixes matter. Don't skip ahead to the correct design.
- **One fix at a time, harness after each.** Otherwise you can't tell which fix
  worked.
- **Every claim has a test.** If the README says it, a test proves it and CI
  runs it.
- **Every failing run is replayable.** Save the seed; a bug you can't reproduce
  is a bug you can't explain in an interview.
- **Log the decision the day you make it.** You'll remember the choice and
  forget the alternative, and the alternative is the interesting part.
