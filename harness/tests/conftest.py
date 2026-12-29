"""Test fixtures: a throwaway PostgreSQL database with the real schemas.

The schema comes from the services' own Flyway migration files, so the
checker is always tested against exactly what the services create.
"""

import os
from pathlib import Path

import psycopg
import pytest

REPO = Path(__file__).resolve().parents[2]
LEDGER_MIGRATIONS = REPO / "ledger-service/src/main/resources/db/migration"
NOTIFICATION_MIGRATIONS = REPO / "notification-service/src/main/resources/db/migration"

ADMIN_DSN = os.environ.get("HARNESS_PG_DSN", "postgresql://ledger:ledger@localhost:5432/ledger")
TEST_DB = "harness_checker_test"


def _migrations(folder: Path) -> list[Path]:
    return sorted(folder.glob("V*__*.sql"), key=lambda p: int(p.name[1:].split("__")[0]))


@pytest.fixture(scope="session")
def test_dsn():
    with psycopg.connect(ADMIN_DSN, autocommit=True) as admin:
        admin.execute(f"DROP DATABASE IF EXISTS {TEST_DB}")
        admin.execute(f"CREATE DATABASE {TEST_DB}")
    dsn = psycopg.conninfo.make_conninfo(ADMIN_DSN, dbname=TEST_DB)
    with psycopg.connect(dsn, autocommit=True) as conn:
        for f in _migrations(LEDGER_MIGRATIONS):
            conn.execute(f.read_text())
        conn.execute("CREATE SCHEMA notification")
        conn.execute("SET search_path TO notification")
        for f in _migrations(NOTIFICATION_MIGRATIONS):
            conn.execute(f.read_text())
    yield dsn
    with psycopg.connect(ADMIN_DSN, autocommit=True) as admin:
        admin.execute(f"DROP DATABASE IF EXISTS {TEST_DB}")


@pytest.fixture
def conn(test_dsn):
    with psycopg.connect(test_dsn, autocommit=True) as c:
        c.execute("TRUNCATE outbox, idempotency_keys, ledger_entries, payments, accounts RESTART IDENTITY CASCADE")
        c.execute("TRUNCATE notification.notifications, notification.processed_events RESTART IDENTITY")
        yield c


@pytest.fixture
def without_balance_check(conn):
    """Drop the ledger's CHECK (balance >= 0) (V3) so a test can corrupt a
    balance below zero, the way v1's schema allowed. Re-added NOT VALID
    afterwards (the corrupt row is still there until the next truncate)."""
    conn.execute("ALTER TABLE accounts DROP CONSTRAINT IF EXISTS accounts_balance_non_negative")
    yield conn
    conn.execute("ALTER TABLE accounts ADD CONSTRAINT accounts_balance_non_negative "
                 "CHECK (balance >= 0) NOT VALID")
