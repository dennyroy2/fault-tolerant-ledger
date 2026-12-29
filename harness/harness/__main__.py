"""Command line: python -m harness <command> [options]. Run with --help for details."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import psycopg

from . import config
from .checker import Ack, check
from .kafka_events import read_all_events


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


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m harness", description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    p = sub.add_parser("check", help="check all seven invariants against the running stack (Step 13)")
    p.add_argument("--acks", type=Path, help="ack log (JSONL) from a load run, to check acknowledged payments exist")
    p.add_argument("--max", type=int, default=10, help="max violations to print per invariant")
    p.set_defaults(func=cmd_check)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
