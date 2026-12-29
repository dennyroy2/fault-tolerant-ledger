"""Aggregate one or more campaign CSVs into a Markdown table (used for the README)."""

from __future__ import annotations

import csv
from pathlib import Path

from .checker import INVARIANT_NAMES


def load(path: Path) -> list[dict]:
    with path.open() as f:
        return list(csv.DictReader(f))


def _i(row: dict, key: str) -> int:
    return int(float(row.get(key) or 0))   # .get: older CSVs lack newer columns


def summarize(paths: list[Path]) -> str:
    lines = ["| Experiment | Runs | Kills | Payments | Runs with any violation | "
             "Money created/destroyed | Requests applied twice+ | Acked but missing | "
             "Balances ≠ history | Overdrafts | Missing events | Duplicate notifications | "
             "Duplicate deliveries (deduplicated) |",
             "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|"]
    per_inv = ["", "| Experiment | " + " | ".join(f"{i}. {n}" for i, n in INVARIANT_NAMES.items()) + " |",
               "|---|" + "---:|" * len(INVARIANT_NAMES)]
    for path in paths:
        rows = load(path)
        name = rows[0]["experiment"] if rows else path.parent.name
        s = lambda k: sum(_i(r, k) for r in rows)
        money = s("money_delta")
        # Not measured before D19 (older CSVs have no such column): say so, not "0".
        deliveries = f"{s('duplicate_deliveries'):,}" if rows and "duplicate_deliveries" in rows[0] else "n/a"
        lines.append(
            f"| {name} | {len(rows)} | {s('kills_ledger') + s('kills_notification')} | {s('payments'):,} | "
            f"{sum(_i(r, 'violations_total') > 0 for r in rows)}/{len(rows)} | "
            f"{'+' if money >= 0 else '−'}${abs(money) / 100:,.2f} | {s('double_applied_requests'):,} | "
            f"{s('missing_acked')} | {s('balance_mismatches')} | {s('overdrafts')} | {s('missing_events')} | "
            f"{s('duplicate_notifications')} | {deliveries} |")
        per_inv.append(f"| {name} | " + " | ".join(
            f"{sum(_i(r, f'inv{i}') > 0 for r in rows)}/{len(rows)}" for i in INVARIANT_NAMES) + " |")
    return "\n".join(lines + per_inv) + "\n\n(second table: runs in which each invariant was violated)"
