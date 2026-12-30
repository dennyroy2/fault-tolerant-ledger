"""One crash run: reset, load + faults at the same time, recover, check."""

from __future__ import annotations

import asyncio
import json
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path

import httpx
import psycopg

from . import config, faults, stack
from .auth import ClientCredentials
from .checker import Report, check
from .kafka_events import consumer_lag, read_all_events
from .loadgen import LoadConfig, LoadStats, create_accounts, load_acks, run_load


@dataclass
class RunResult:
    seed: int
    kills: list[dict]
    load: LoadStats
    report: Report
    duration_s: float
    out_dir: Path
    notes: list[str] = field(default_factory=list)


def wait_for_notifications(timeout_s: float = 120) -> bool:
    """Wait until the notification service has consumed every event (lag 0)."""
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        if consumer_lag() == 0:
            time.sleep(1)                 # let the last batch's inserts land
            if consumer_lag() == 0:
                return True
        time.sleep(1)
    return False


def unpublished_outbox(conn: psycopg.Connection) -> int:
    """Outbox rows not yet sent to Kafka (Step 20+). 0 if there's no outbox."""
    if not conn.execute("SELECT to_regclass('public.outbox')").fetchone()[0]:
        return 0
    return conn.execute("SELECT count(*) FROM outbox WHERE published_at IS NULL").fetchone()[0]


def wait_for_outbox(timeout_s: float = 120) -> bool:
    """Wait until the ledger's outbox relay has published every committed event.

    With the outbox (Step 20), an event can legitimately still be waiting in
    the database right after a restart. Reading Kafka before the relay catches
    up would report events as lost when they're only late.
    """
    deadline = time.monotonic() + timeout_s
    with psycopg.connect(config.PG_DSN, autocommit=True) as conn:
        while time.monotonic() < deadline:
            if unpublished_outbox(conn) == 0:
                return True
            time.sleep(0.5)
    return False


def check_audit_chain(metrics: dict) -> list[str]:
    """Step 27: after the kills, the audit chain must be intact and hold one
    entry per account opened and per payment made (each is written in the
    same transaction as its change). Adds metrics; returns notes on failure.
    """
    try:
        with httpx.Client(base_url=config.LEDGER_URL, auth=ClientCredentials(), timeout=60) as c:
            response = c.get("/audit/verification")
            response.raise_for_status()
            v = response.json()
    except httpx.HTTPError as e:
        metrics["audit_chain_intact"] = None
        return [f"audit chain not verified: {e}"]
    with psycopg.connect(config.PG_DSN) as conn:
        expected = conn.execute("SELECT (SELECT count(*) FROM accounts) + (SELECT count(*) FROM payments)").fetchone()[0]
    metrics["audit_chain_intact"] = v["intact"]
    metrics["audit_entries"] = v["entriesChecked"]
    metrics["audit_missing_entries"] = expected - v["entriesChecked"]
    notes = []
    if not v["intact"]:
        notes.append(f"AUDIT CHAIN BROKEN at {[(b['seq'], b['problem']) for b in v['breaks']]}")
    if v["entriesChecked"] != expected:
        notes.append(f"AUDIT ENTRIES {v['entriesChecked']} != accounts + payments {expected}")
    return notes


def check_reconciliation(metrics: dict) -> list[str]:
    """Step 29: run the ledger's own reconciliation job after the kills. It
    checks much of what the harness checks, but from inside the service and in
    Java, so the two must agree: zero mismatches. Adds metrics; returns notes
    on failure.
    """
    try:
        with httpx.Client(base_url=config.LEDGER_URL, auth=ClientCredentials(), timeout=120) as c:
            response = c.post("/reconciliation/runs")
            response.raise_for_status()
            r = response.json()
    except httpx.HTTPError as e:
        metrics["reconciliation_mismatches"] = None
        return [f"reconciliation not run: {e}"]
    metrics["reconciliation_mismatches"] = r["mismatchCount"]
    if r["mismatchCount"]:
        return [f"RECONCILIATION found {r['mismatchCount']} mismatches: {r['mismatchesByCheck']}"]
    return []


def run_once(seed: int, load_cfg: LoadConfig, fault_cfg: faults.FaultConfig | None,
             out_dir: Path) -> RunResult:
    out_dir.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    load_cfg.seed = seed
    kills = faults.schedule(seed, load_cfg.duration_s, fault_cfg) if fault_cfg else []

    stack.reset()

    async def load_and_faults():
        async with httpx.AsyncClient(base_url=config.LEDGER_URL, auth=ClientCredentials()) as c:
            ids = await create_accounts(c, load_cfg.accounts, load_cfg.opening_balance)
        kill_log: list[dict] = []
        t0 = time.monotonic()
        stats, _ = await asyncio.gather(run_load(load_cfg, ids, out_dir / "acks.jsonl"),
                                        faults.inject(kills, t0, kill_log))
        return stats, kill_log

    stats, kill_log = asyncio.run(load_and_faults())

    notes = []
    stack.ensure_running()
    if not wait_for_outbox():
        notes.append("outbox still has unpublished events after 120s; invariant 6 may show missing events")
    if not wait_for_notifications():
        notes.append("notification consumer still lagging after 120s; invariant 7 may show missing notifications")

    events, malformed = read_all_events()
    with psycopg.connect(config.PG_DSN) as conn:
        report = check(conn, events, load_acks(out_dir / "acks.jsonl"))
    if malformed:
        report.metrics["malformed_events"] = malformed
    notes.extend(check_audit_chain(report.metrics))
    notes.extend(check_reconciliation(report.metrics))

    result = RunResult(seed, kill_log, stats, report, round(time.monotonic() - started, 1), out_dir, notes)
    (out_dir / "result.json").write_text(json.dumps({
        "seed": seed, "load_config": asdict(load_cfg), "kills": kill_log, "load": asdict(stats),
        "metrics": report.metrics, "violation_counts": report.counts(),
        "violations": [str(v) for v in report.violations], "notes": notes,
    }, indent=2))
    return result
