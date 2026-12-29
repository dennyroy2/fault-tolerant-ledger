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

---

## Open decisions (settle before the step noted)

## O1. Source of truth for balances (before Step 8)

- **Options:**
  (a) `accounts.balance` is a cached value, updated in the *same transaction*
      as the ledger lines;
  (b) no stored balance, always `SUM(ledger_entries.amount)`.
- **Leaning:** (a). The roadmap's v1/v2 story (lost updates, `FOR UPDATE`,
  conditional updates) depends on a stored balance that can be raced. Ledger
  lines stay the audit trail, and invariant 4 checks that both agree.

## O2. Idempotency key scope (before Step 19)

- **Options:** request ID unique (a) globally, or (b) per client
  (`UNIQUE (client_id, request_id)`).
- **Leaning:** (b). Two independent clients can't collide by accident, and it
  matches how real payment APIs scope idempotency keys. Needs Phase 4's client
  identity to be fully meaningful.

## O3. Event format and IDs (before Step 10)

- **Must include:** a unique `eventId` (UUID) and the `paymentId` in every
  event. The idempotent consumer (Step 21) depends on this.
- **Still to choose:** JSON vs. Avro/Protobuf. Leaning JSON for Phase 1
  (readable in logs, no schema registry).
