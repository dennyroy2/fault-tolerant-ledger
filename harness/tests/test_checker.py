"""Step 13 success criteria: the checker passes on clean data, and each kind
of manual corruption is caught and attributed to the right invariant."""

import uuid

from harness.checker import Ack, Event, check


def account(conn, opening: int) -> int:
    aid = conn.execute("INSERT INTO accounts (owner_client, balance) VALUES ('t', %s) RETURNING id",
                       (opening,)).fetchone()[0]
    if opening:
        conn.execute("INSERT INTO ledger_entries (account_id, kind, amount) VALUES (%s, 'OPENING_BALANCE', %s)",
                     (aid, opening))
    return aid


def payment(conn, frm: int, to: int, amount: int, request_id: str | None = None) -> int:
    """What a correct payment writes: balances, payment row, two lines."""
    conn.execute("UPDATE accounts SET balance = balance - %s WHERE id = %s", (amount, frm))
    conn.execute("UPDATE accounts SET balance = balance + %s WHERE id = %s", (amount, to))
    pid = conn.execute("""INSERT INTO payments (request_id, from_account_id, to_account_id, amount, status)
                          VALUES (%s, %s, %s, %s, 'COMPLETED') RETURNING id""",
                       (request_id or str(uuid.uuid4()), frm, to, amount)).fetchone()[0]
    conn.execute("INSERT INTO ledger_entries (account_id, payment_id, kind, amount) VALUES (%s, %s, 'PAYMENT', %s)",
                 (frm, pid, -amount))
    conn.execute("INSERT INTO ledger_entries (account_id, payment_id, kind, amount) VALUES (%s, %s, 'PAYMENT', %s)",
                 (to, pid, amount))
    return pid


def notify(conn, pid: int) -> None:
    conn.execute("""INSERT INTO notification.notifications (event_id, payment_id, recipient_account_id, amount, message)
                    VALUES (%s, %s, 0, 0, 'test')""", (uuid.uuid4(), pid))


def healthy_world(conn):
    """Two accounts, three payments, each with one event, one ack and one notification."""
    a, b = account(conn, 10_000), account(conn, 5_000)
    pids = [payment(conn, a, b, 1_000, "r1"), payment(conn, b, a, 300, "r2"), payment(conn, a, b, 50, "r3")]
    for pid in pids:
        notify(conn, pid)
    events = [Event(str(uuid.uuid4()), pid) for pid in pids]
    acks = [Ack(f"r{i + 1}", pid) for i, pid in enumerate(pids)]
    return a, b, pids, events, acks


def only(report, invariant):
    return [v for v in report.violations if v.invariant == invariant]


def test_clean_data_passes(conn):
    *_, events, acks = healthy_world(conn)
    report = check(conn, events, acks)
    assert report.ok, report.format()
    assert report.metrics["money_delta"] == 0


def test_edited_balance_breaks_conservation_and_history(conn):
    a, _, _, events, acks = healthy_world(conn)
    conn.execute("UPDATE accounts SET balance = balance + 250 WHERE id = %s", (a,))

    report = check(conn, events, acks)

    assert report.counts() == {1: 1, 2: 0, 3: 0, 4: 1, 5: 0, 6: 0, 7: 0}
    assert "250 cents created" in str(only(report, 1)[0])
    assert f"account {a}" in str(only(report, 4)[0]) and "off by +250" in str(only(report, 4)[0])


def test_deleted_ledger_line_breaks_balanced_entries_and_history(conn):
    _, b, pids, events, acks = healthy_world(conn)
    conn.execute("DELETE FROM ledger_entries WHERE payment_id = %s AND amount > 0", (pids[0],))

    report = check(conn, events, acks)

    assert report.counts()[3] == 1 and f"payment {pids[0]} has 1 ledger lines" in str(only(report, 3)[0])
    assert report.counts()[4] == 1 and f"account {b}" in str(only(report, 4)[0])
    assert report.counts()[1] == 0   # stored balances weren't touched


def test_duplicate_notification_breaks_invariant_7(conn):
    *_, pids, events, acks = healthy_world(conn)
    notify(conn, pids[1])

    report = check(conn, events, acks)

    assert report.counts() == {1: 0, 2: 0, 3: 0, 4: 0, 5: 0, 6: 0, 7: 1}
    assert f"payment {pids[1]} notified 2 times" in str(only(report, 7)[0])
    assert report.metrics["duplicate_notifications"] == 1


def test_missing_notification_breaks_invariant_7(conn):
    *_, pids, events, acks = healthy_world(conn)
    conn.execute("DELETE FROM notification.notifications WHERE payment_id = %s", (pids[2],))

    report = check(conn, events, acks)

    assert only(report, 7) and "never notified" in str(only(report, 7)[0])


def test_request_applied_twice_breaks_exactly_once(conn):
    a, b, _, events, acks = healthy_world(conn)
    retry = payment(conn, a, b, 1_000, "r1")   # same request id as the first payment
    notify(conn, retry)
    events.append(Event(str(uuid.uuid4()), retry))

    report = check(conn, events, acks)

    assert report.counts()[2] == 1
    assert "request 'r1' applied 2 times" in str(only(report, 2)[0])
    assert report.metrics["extra_payments"] == 1
    assert report.counts()[1] == 0   # a double-applied payment moves money but doesn't create it


def test_acknowledged_payment_that_does_not_exist(conn):
    *_, events, acks = healthy_world(conn)
    acks.append(Ack("ghost", 999))

    report = check(conn, events, acks)

    assert report.counts()[2] == 1 and "acknowledged payment 999" in str(only(report, 2)[0])


def test_missing_conflicting_and_phantom_events(conn):
    *_, pids, events, acks = healthy_world(conn)
    events = [e for e in events if e.payment_id != pids[0]]          # lost
    events.append(Event(str(uuid.uuid4()), pids[1]))                 # a second, DIFFERENT event
    events.append(Event(str(uuid.uuid4()), 424242))                  # phantom

    report = check(conn, events, acks)

    details = [str(v) for v in only(report, 6)]
    assert len(details) == 3
    assert any(f"payment {pids[0]} committed but no event" in d for d in details)
    assert any(f"payment {pids[1]} has 2 different events" in d for d in details)
    assert any("payment 424242, which was never committed" in d for d in details)
    assert report.metrics["conflicting_events"] == 1


def test_redelivered_copies_of_one_event_are_counted_not_violations(conn):
    # D19: the outbox relay can resend an event (same eventId). That's
    # at-least-once delivery, deduplicated by the consumer, not a violation.
    *_, pids, events, acks = healthy_world(conn)
    resent = [e for e in events if e.payment_id in (pids[0], pids[1])]
    events = events + resent + resent[:1]                            # pids[0] x3, pids[1] x2

    report = check(conn, events, acks)

    assert only(report, 6) == []
    assert report.metrics["duplicate_deliveries"] == 3
    assert report.metrics["conflicting_events"] == 0


def test_overdraft_in_stored_balance(conn, without_balance_check):
    a, b, *_ = healthy_world(conn)
    conn.execute("UPDATE accounts SET balance = -10 WHERE id = %s", (a,))
    conn.execute("UPDATE ledger_entries SET amount = amount - (SELECT balance FROM accounts WHERE id = %s) - 10 "
                 "WHERE account_id = %s AND kind = 'OPENING_BALANCE'", (a, a))

    report = check(conn, None, None)

    assert f"account {a} overdrawn" in str(only(report, 5)[0])
    assert 6 in report.skipped


def test_violation_messages_name_the_invariant(conn):
    a, *_ = healthy_world(conn)
    conn.execute("UPDATE accounts SET balance = 0 WHERE id = %s", (a,))

    text = check(conn).format()

    assert "[1] conservation" in text and "VIOLATION" in text
