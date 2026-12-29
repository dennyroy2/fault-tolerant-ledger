"""Command line: python -m harness <command> [options]. Run with --help for details."""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from pathlib import Path

import httpx

import psycopg

from . import config
from .checker import Ack, check
from .kafka_events import read_all_events
from .loadgen import LoadConfig, create_accounts, run_load, stats_dict

RUNS_DIR = Path(__file__).resolve().parents[1] / "results" / "runs"


def load_acks(path: Path) -> list[Ack]:
    acks = []
    for line in path.read_text().splitlines():
        rec = json.loads(line)
        if rec.get("status") == 201:
            acks.append(Ack(rec["request_id"], int(rec["payment_id"])))
    return acks


def cmd_check(args) -> int:
    events, malformed = read_all_events()
    acks = load_acks(args.acks) if args.acks else None
    with psycopg.connect(config.PG_DSN) as conn:
        report = check(conn, events, acks)
    if malformed:
        report.metrics["malformed_events"] = malformed
    print("Invariant check" + (f" (acks from {args.acks})" if args.acks else " (no ack log: invariant 2 checks duplicates only)"))
    print(report.format(args.max))
    return 0 if report.ok else 1


def add_load_args(p: argparse.ArgumentParser) -> None:
    d = LoadConfig()
    p.add_argument("--concurrency", type=int, default=d.concurrency, help="simultaneous clients")
    p.add_argument("--duration", type=float, default=d.duration_s, help="seconds of load")
    p.add_argument("--accounts", type=int, default=d.accounts, help="account pool size")
    p.add_argument("--duplicate-rate", type=float, default=d.duplicate_rate,
                   help="fraction of payments deliberately sent twice")
    p.add_argument("--seed", type=int, default=d.seed)


def load_config(args) -> LoadConfig:
    return LoadConfig(concurrency=args.concurrency, duration_s=args.duration, accounts=args.accounts,
                      duplicate_rate=args.duplicate_rate, seed=args.seed)


def cmd_load(args) -> int:
    cfg = load_config(args)
    out = RUNS_DIR / f"{time.strftime('%Y%m%d-%H%M%S')}-load-seed{cfg.seed}"

    async def go():
        async with httpx.AsyncClient(base_url=config.LEDGER_URL) as c:
            ids = await create_accounts(c, cfg.accounts, cfg.opening_balance)
        return ids, await run_load(cfg, ids, out / "acks.jsonl")

    t = time.monotonic()
    ids, stats = asyncio.run(go())
    print(f"Load: {cfg.concurrency} clients x {cfg.duration_s:.0f}s over accounts {ids[0]}..{ids[-1]} "
          f"(finished in {time.monotonic() - t:.1f}s)")
    print(json.dumps(stats_dict(stats), indent=2))
    print(f"Ack log: {out / 'acks.jsonl'}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m harness", description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("check", help="check all seven invariants against the running stack (Step 13)")
    p.add_argument("--acks", type=Path, help="ack log (JSONL) from a load run, to check acknowledged payments exist")
    p.add_argument("--max", type=int, default=10, help="max violations to print per invariant")
    p.set_defaults(func=cmd_check)

    p = sub.add_parser("load", help="run the load generator against the running ledger (Step 14)")
    add_load_args(p)
    p.set_defaults(func=cmd_load)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
