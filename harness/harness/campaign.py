"""Many crash runs in a row, one CSV row each (Step 16).

Results go to results/<name>/:
  runs.csv               one row per run: seed, kills, violations per invariant, damage
  run-<n>-seed<s>.json   full details of each run, including every violation

Replay any run with: python -m harness crash --seed <s> <same options>
"""

from __future__ import annotations

import csv
import shutil
import time
from dataclasses import replace
from pathlib import Path

from . import config, faults
from .loadgen import LoadConfig
from .runner import RunResult, run_once

RESULTS = Path(__file__).resolve().parents[1] / "results"

DAMAGE = ["money_delta", "double_applied_requests", "extra_payments", "missing_acked", "unbalanced_payments",
          "balance_mismatches", "overdrafts", "missing_events", "duplicate_events", "phantom_events",
          "conflicting_events", "duplicate_deliveries",
          "missing_notifications", "duplicate_notifications", "phantom_notifications"]

COLUMNS = (["run", "seed", "experiment", "concurrency", "accounts", "duplicate_rate", "duration_s",
            "kills_ledger", "kills_notification", "requests", "acked", "retries", "gave_up", "payments",
            "violations_total"] + [f"inv{i}" for i in range(1, 8)] + DAMAGE + ["run_seconds", "notes"])


def row(n: int, name: str, cfg: LoadConfig, r: RunResult) -> dict:
    counts = r.report.counts()
    m = r.report.metrics
    return {
        "run": n, "seed": r.seed, "experiment": name, "concurrency": cfg.concurrency, "accounts": cfg.accounts,
        "duplicate_rate": cfg.duplicate_rate, "duration_s": cfg.duration_s,
        "kills_ledger": sum(k["service"] == config.LEDGER_SERVICE for k in r.kills),
        "kills_notification": sum(k["service"] == config.NOTIFICATION_SERVICE for k in r.kills),
        "requests": r.load.requests, "acked": r.load.acked, "retries": r.load.retries, "gave_up": r.load.gave_up,
        "payments": m.get("payments", 0), "violations_total": len(r.report.violations),
        **{f"inv{i}": counts[i] for i in range(1, 8)},
        **{k: m.get(k, 0) for k in DAMAGE},
        "run_seconds": r.duration_s, "notes": "; ".join(r.notes),
    }


def run_campaign(name: str, runs: int, seed_start: int, load_cfg: LoadConfig,
                 fault_cfg: faults.FaultConfig | None) -> Path:
    out = RESULTS / name
    out.mkdir(parents=True, exist_ok=True)
    csv_path = out / "runs.csv"
    with csv_path.open("w", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=COLUMNS)
        writer.writeheader()
        for n in range(1, runs + 1):
            seed = seed_start + n - 1
            cfg = replace(load_cfg)
            raw = RESULTS / "runs" / f"{time.strftime('%Y%m%d-%H%M%S')}-{name}-seed{seed}"
            result = run_once(seed, cfg, fault_cfg, raw)
            shutil.copy(raw / "result.json", out / f"run-{n:02d}-seed{seed}.json")
            writer.writerow(row(n, name, cfg, result))
            f.flush()
            c = result.report.counts()
            print(f"  run {n:>2}/{runs} seed {seed:>4}: {len(result.kills)} kills, {result.report.metrics.get('payments', 0):>5} "
                  f"payments, money {result.report.metrics.get('money_delta', 0):+9d}c, violations "
                  + " ".join(f"{i}:{c[i]}" for i in range(1, 8)), flush=True)
    return csv_path


def violated_runs(csv_path: Path) -> list[dict]:
    """The rows of a campaign CSV in which any invariant was violated (Step 23)."""
    with csv_path.open() as f:
        return [r for r in csv.DictReader(f) if int(r["violations_total"] or 0) > 0]


def annotation(csv_path: Path) -> str:
    """A GitHub Actions workflow command summarizing one campaign CSV.

    ::error:: if any run violated an invariant, naming how many runs broke
    each one and their seeds; ::notice:: if all runs were clean.
    """
    from .checker import INVARIANT_NAMES
    name = csv_path.parent.name
    if not csv_path.exists():
        return f"::error title={name}::no results (the campaign did not finish; see the step log)"
    with csv_path.open() as f:
        rows = list(csv.DictReader(f))
    bad = [r for r in rows if int(r["violations_total"] or 0) > 0]
    if not bad:
        return f"::notice title={name}::all {len(rows)} runs held all seven invariants"
    broken = ", ".join(f"{i}. {n} in {sum(int(r[f'inv{i}'] or 0) > 0 for r in rows)}"
                       for i, n in INVARIANT_NAMES.items() if any(int(r[f"inv{i}"] or 0) > 0 for r in rows))
    return (f"::error title={name}::{len(bad)}/{len(rows)} runs violated invariants ({broken}); "
            f"seeds {', '.join(r['seed'] for r in bad)}")
