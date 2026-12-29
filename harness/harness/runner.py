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


def run_once(seed: int, load_cfg: LoadConfig, fault_cfg: faults.FaultConfig | None,
             out_dir: Path) -> RunResult:
    out_dir.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    load_cfg.seed = seed
    kills = faults.schedule(seed, load_cfg.duration_s, fault_cfg) if fault_cfg else []

    stack.reset()

    async def load_and_faults():
        async with httpx.AsyncClient(base_url=config.LEDGER_URL) as c:
            ids = await create_accounts(c, load_cfg.accounts, load_cfg.opening_balance)
        kill_log: list[dict] = []
        t0 = time.monotonic()
        stats, _ = await asyncio.gather(run_load(load_cfg, ids, out_dir / "acks.jsonl"),
                                        faults.inject(kills, t0, kill_log))
        return stats, kill_log

    stats, kill_log = asyncio.run(load_and_faults())

    notes = []
    stack.ensure_running()
    if not wait_for_notifications():
        notes.append("notification consumer still lagging after 120s; invariant 7 may show missing notifications")

    events, malformed = read_all_events()
    with psycopg.connect(config.PG_DSN) as conn:
        report = check(conn, events, load_acks(out_dir / "acks.jsonl"))
    if malformed:
        report.metrics["malformed_events"] = malformed

    result = RunResult(seed, kill_log, stats, report, round(time.monotonic() - started, 1), out_dir, notes)
    (out_dir / "result.json").write_text(json.dumps({
        "seed": seed, "load_config": asdict(load_cfg), "kills": kill_log, "load": asdict(stats),
        "metrics": report.metrics, "violation_counts": report.counts(),
        "violations": [str(v) for v in report.violations], "notes": notes,
    }, indent=2))
    return result
