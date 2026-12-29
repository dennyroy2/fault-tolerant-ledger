"""Invariant checker (Step 13).

Connects straight to PostgreSQL, from outside the services, and checks the
seven invariants from LEDGER-ROADMAP.md. Kafka events and the load
generator's acknowledgement log are passed in, so the checks are plain
functions that tests can feed with hand-made data.

Every violation names the invariant, the records involved, and by how much.
"""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass, field

import psycopg

INVARIANT_NAMES = {
    1: "conservation",
    2: "exactly-once payments",
    3: "balanced entries",
    4: "balances match history",
    5: "no overdrafts",
    6: "events match payments",
    7: "no duplicate side effects",
}


@dataclass(frozen=True)
class Event:
    """One PaymentCompleted message read from Kafka."""
    event_id: str
    payment_id: int


@dataclass(frozen=True)
class Ack:
    """One 201 response the load generator received: the client was told it succeeded."""
    request_id: str
    payment_id: int


@dataclass(frozen=True)
class Violation:
    invariant: int
    detail: str

    def __str__(self) -> str:
        return f"Invariant {self.invariant} ({INVARIANT_NAMES[self.invariant]}): {self.detail}"


@dataclass
class Report:
    violations: list[Violation] = field(default_factory=list)
    metrics: dict[str, int] = field(default_factory=dict)
    skipped: list[int] = field(default_factory=list)

    @property
    def ok(self) -> bool:
        return not self.violations

    def counts(self) -> dict[int, int]:
        c = Counter(v.invariant for v in self.violations)
        return {i: c.get(i, 0) for i in INVARIANT_NAMES}

    def add(self, invariant: int, detail: str) -> None:
        self.violations.append(Violation(invariant, detail))

    def format(self, max_per_invariant: int = 10) -> str:
        lines = []
        for i, name in INVARIANT_NAMES.items():
            vs = [v for v in self.violations if v.invariant == i]
            status = "SKIPPED" if i in self.skipped else ("OK" if not vs else f"{len(vs)} VIOLATION(S)")
            lines.append(f"  [{i}] {name:<26} {status}")
            for v in vs[:max_per_invariant]:
                lines.append(f"        - {v.detail}")
            if len(vs) > max_per_invariant:
                lines.append(f"        ... and {len(vs) - max_per_invariant} more")
        lines.append("  metrics: " + ", ".join(f"{k}={v}" for k, v in self.metrics.items()))
        return "\n".join(lines)


def check(conn: psycopg.Connection, events: list[Event] | None = None,
          acks: list[Ack] | None = None) -> Report:
    """Run every invariant check. Pass events=None / acks=None to skip the parts needing them."""
    r = Report()
    _conservation(conn, r)
    _exactly_once(conn, r, acks)
    _balanced_entries(conn, r)
    _balances_match_history(conn, r)
    _no_overdrafts(conn, r)
    if events is None:
        r.skipped.append(6)
    else:
        _events_match_payments(conn, r, events)
    _no_duplicate_side_effects(conn, r)
    # Not an invariant, but explains missing events if the relay hadn't caught up.
    if _one(conn, "SELECT to_regclass('public.outbox') IS NOT NULL"):
        r.metrics["unpublished_outbox"] = _one(conn, "SELECT count(*) FROM outbox WHERE published_at IS NULL")
    return r


def _rows(conn: psycopg.Connection, sql: str, params: tuple = ()) -> list[tuple]:
    with conn.cursor() as cur:
        cur.execute(sql, params)
        return cur.fetchall()


def _one(conn: psycopg.Connection, sql: str):
    return _rows(conn, sql)[0][0]


def _conservation(conn, r: Report) -> None:
    total = _one(conn, "SELECT coalesce(sum(balance), 0)::bigint FROM accounts")
    opening = _one(conn, "SELECT coalesce(sum(amount), 0)::bigint FROM ledger_entries WHERE kind = 'OPENING_BALANCE'")
    delta = int(total - opening)
    r.metrics.update(accounts=_one(conn, "SELECT count(*) FROM accounts"),
                     total_balance=int(total), total_opening=int(opening), money_delta=delta)
    if delta != 0:
        verb = "created" if delta > 0 else "destroyed"
        r.add(1, f"total balance {total} != total opening balances {opening}: "
                 f"{abs(delta)} cents {verb}")


def _exactly_once(conn, r: Report, acks: list[Ack] | None) -> None:
    # (a) Request applied more than once: several payments share one request ID.
    dupes = _rows(conn, """
        SELECT request_id, count(*), array_agg(id ORDER BY id), (sum(amount) - min(amount))::bigint
        FROM payments WHERE request_id IS NOT NULL
        GROUP BY request_id HAVING count(*) > 1
        ORDER BY request_id""")
    for request_id, n, ids, extra_amount in dupes:
        r.add(2, f"request {request_id!r} applied {n} times (payments {list(ids)}), "
                 f"{extra_amount} cents moved more than once")
    r.metrics["payments"] = _one(conn, "SELECT count(*) FROM payments")
    r.metrics["double_applied_requests"] = len(dupes)
    r.metrics["extra_payments"] = sum(n - 1 for _, n, _, _ in dupes)

    # (b) Acknowledged payment missing: the client got 201 but it isn't there.
    if acks is None:
        return
    acked_ids = {a.payment_id for a in acks}
    existing = {row[0] for row in _rows(conn, "SELECT id FROM payments WHERE id = ANY(%s)", (list(acked_ids),))}
    missing = [a for a in acks if a.payment_id not in existing]
    for a in missing:
        r.add(2, f"acknowledged payment {a.payment_id} (request {a.request_id!r}) does not exist")
    r.metrics["acked"] = len(acks)
    r.metrics["missing_acked"] = len(missing)


def _balanced_entries(conn, r: Report) -> None:
    bad = _rows(conn, """
        SELECT p.id, count(e.id), coalesce(sum(e.amount), 0)::bigint
        FROM payments p LEFT JOIN ledger_entries e ON e.payment_id = p.id
        GROUP BY p.id
        HAVING count(e.id) <> 2 OR coalesce(sum(e.amount), 0) <> 0
        ORDER BY p.id""")
    for pid, n, total in bad:
        r.add(3, f"payment {pid} has {n} ledger lines summing to {total} (expected 2 lines summing to 0)")
    r.metrics["unbalanced_payments"] = len(bad)


def _balances_match_history(conn, r: Report) -> None:
    bad = _rows(conn, """
        SELECT a.id, a.balance, coalesce(sum(e.amount), 0)::bigint
        FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id
        GROUP BY a.id, a.balance
        HAVING a.balance <> coalesce(sum(e.amount), 0)
        ORDER BY a.id""")
    for aid, balance, history in bad:
        r.add(4, f"account {aid} balance {balance} but its ledger lines sum to {history} "
                 f"(off by {balance - history:+d})")
    r.metrics["balance_mismatches"] = len(bad)


def _no_overdrafts(conn, r: Report) -> None:
    # The stored balance, and the balance its history says it should have:
    # under v1's lost updates these differ, and the history can go negative
    # even when the stored number doesn't.
    bad = _rows(conn, """
        SELECT a.id, a.balance, coalesce(sum(e.amount), 0)::bigint AS history
        FROM accounts a LEFT JOIN ledger_entries e ON e.account_id = a.id
        GROUP BY a.id, a.balance
        HAVING a.balance < 0 OR coalesce(sum(e.amount), 0) < 0
        ORDER BY a.id""")
    for aid, balance, history in bad:
        which = "stored balance" if balance < 0 else "ledger history"
        r.add(5, f"account {aid} overdrawn ({which}): stored {balance}, history {history}")
    r.metrics["overdrafts"] = len(bad)


def _events_match_payments(conn, r: Report, events: list[Event]) -> None:
    """Invariant 6: every committed payment has exactly one event, one eventId (D19).

    Delivery is at-least-once (the outbox relay can resend, D17), so the same
    event can be on Kafka more than once. Copies with the SAME eventId are one
    event delivered twice. The consumer deduplicates them, and invariant 7
    checks it did. They're counted (duplicate_deliveries) but aren't a
    violation. A violation is a lost event, a phantom event, or two DIFFERENT
    eventIds for one payment: the ledger created the event twice, and no
    consumer could tell the copies apart.
    """
    payment_ids = {row[0] for row in _rows(conn, "SELECT id FROM payments")}
    copies = Counter(e.payment_id for e in events)
    distinct: dict[int, set[str]] = {}
    for e in events:
        distinct.setdefault(e.payment_id, set()).add(e.event_id)

    missing = sorted(payment_ids - copies.keys())
    conflicting = sorted((pid, ids) for pid, ids in distinct.items() if len(ids) > 1 and pid in payment_ids)
    phantom = sorted(pid for pid in copies if pid not in payment_ids)

    for pid in missing:
        r.add(6, f"payment {pid} committed but no event was published")
    for pid, ids in conflicting:
        r.add(6, f"payment {pid} has {len(ids)} different events (eventIds {sorted(ids)}), expected 1")
    for pid in phantom:
        r.add(6, f"event(s) for payment {pid}, which was never committed")
    r.metrics.update(
        events=len(events), missing_events=len(missing), phantom_events=len(phantom),
        conflicting_events=len(conflicting),
        # Extra copies of an event already on the topic (same eventId): at-least-once
        # delivery at work. Not a violation; invariant 7 shows they were deduplicated.
        duplicate_deliveries=sum(copies[pid] - len(ids) for pid, ids in distinct.items() if pid in payment_ids),
        # All extra copies, whatever their eventId (what v1-Step 20 CSVs called duplicate_events).
        duplicate_events=sum(n - 1 for pid, n in copies.items() if n > 1 and pid in payment_ids))


def _no_duplicate_side_effects(conn, r: Report) -> None:
    # Notifications per committed payment, plus notifications whose payment
    # doesn't exist (phantoms).
    rows = _rows(conn, """
        WITH counts AS (
            SELECT payment_id, count(*) AS n FROM notification.notifications GROUP BY payment_id
        )
        SELECT coalesce(p.id, c.payment_id), p.id IS NOT NULL, coalesce(c.n, 0)
        FROM payments p
        FULL OUTER JOIN counts c ON c.payment_id = p.id
        WHERE p.id IS NULL OR coalesce(c.n, 0) <> 1
        ORDER BY 1""")
    missing = dup = phantom = 0
    for pid, committed, n in rows:
        if not committed:
            phantom += 1
            r.add(7, f"{n} notification(s) for payment {pid}, which was never committed")
        elif n == 0:
            missing += 1
            r.add(7, f"payment {pid} committed but never notified")
        else:
            dup += n - 1
            r.add(7, f"payment {pid} notified {n} times (expected 1)")
    r.metrics.update(notifications=_one(conn, "SELECT count(*) FROM notification.notifications"),
                     missing_notifications=missing, duplicate_notifications=dup,
                     phantom_notifications=phantom)
