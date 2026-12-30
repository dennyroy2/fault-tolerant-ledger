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
from .auth import ClientCredentials
from .checker import check
from .kafka_events import read_all_events
from . import faults
from .loadgen import LoadConfig, create_accounts, load_acks, run_load, stats_dict
from . import metrics
from . import bench, chart, stack

RUNS_DIR = Path(__file__).resolve().parents[1] / "results" / "runs"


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
        async with httpx.AsyncClient(base_url=config.LEDGER_URL, auth=ClientCredentials()) as c:
            ids = await create_accounts(c, cfg.accounts, cfg.opening_balance)
        return ids, await run_load(cfg, ids, out / "acks.jsonl")

    t = time.monotonic()
    ids, stats = asyncio.run(go())
    print(f"Load: {cfg.concurrency} clients x {cfg.duration_s:.0f}s over accounts {ids[0]}..{ids[-1]} "
          f"(finished in {time.monotonic() - t:.1f}s)")
    print(json.dumps(stats_dict(stats), indent=2))
    print(f"Ack log: {out / 'acks.jsonl'}")
    return 0


def add_fault_args(p: argparse.ArgumentParser) -> None:
    d = faults.FaultConfig()
    p.add_argument("--no-faults", action="store_true", help="load only, no kills")
    p.add_argument("--kill", choices=["both", "ledger", "notification"], default="both",
                   help="which services the injector kills")
    p.add_argument("--min-gap", type=float, default=d.min_gap_s, help="min seconds up between kills")
    p.add_argument("--max-gap", type=float, default=d.max_gap_s)
    p.add_argument("--min-down", type=float, default=d.min_down_s, help="min seconds dead before restart")
    p.add_argument("--max-down", type=float, default=d.max_down_s)


def fault_config(args) -> faults.FaultConfig | None:
    if args.no_faults:
        return None
    services = {"both": (config.LEDGER_SERVICE, config.NOTIFICATION_SERVICE),
                "ledger": (config.LEDGER_SERVICE,), "notification": (config.NOTIFICATION_SERVICE,)}[args.kill]
    return faults.FaultConfig(services, args.min_gap, args.max_gap, args.min_down, args.max_down)


def cmd_schedule(args) -> int:
    kills = faults.schedule(args.seed, args.duration, fault_config(args) or faults.FaultConfig(services=()))
    print(f"Kill schedule for seed {args.seed}, {args.duration:.0f}s:")
    for k in kills:
        print(f"  t={k.at_s:7.3f}s  SIGKILL {k.service:<21} restart after {k.down_s:.3f}s")
    return 0


def cmd_crash(args) -> int:
    from .runner import run_once
    cfg = load_config(args)
    out = RUNS_DIR / f"{time.strftime('%Y%m%d-%H%M%S')}-crash-seed{cfg.seed}"
    print(f"Crash run, seed {cfg.seed}: resetting stack, then {cfg.concurrency} clients x {cfg.duration_s:.0f}s ...")
    result = run_once(cfg.seed, cfg, fault_config(args), out)
    for k in result.kills:
        print(f"  killed {k['service']:<21} at {k['killed_at_s']:6.2f}s, restarted at {k['restarted_at_s']:6.2f}s")
    print(f"  load: {result.load.requests} requests, {result.load.acked} acked, {result.load.retries} retries, "
          f"{result.load.gave_up} gave up")
    print(result.report.format(args.max))
    m = result.report.metrics
    if m.get("audit_chain_intact") is not None:   # Step 27
        print(f"  audit chain: {'intact' if m['audit_chain_intact'] else 'BROKEN'}, "
              f"{m['audit_entries']} entries, {m['audit_missing_entries']} missing")
    if m.get("reconciliation_mismatches") is not None:   # Step 29
        print(f"  reconciliation: {m['reconciliation_mismatches']} mismatches")
    for note in result.notes:
        print(f"  NOTE: {note}")
    print(f"  details: {out / 'result.json'}")
    return 0 if result.report.ok else 1


def cmd_campaign(args) -> int:
    from .campaign import run_campaign
    cfg = load_config(args)
    print(f"Campaign {args.name!r}: {args.runs} runs from seed {args.seed}, {cfg.concurrency} clients x "
          f"{cfg.duration_s:.0f}s, {cfg.accounts} accounts, faults={'off' if args.no_faults else args.kill}")
    path = run_campaign(args.name, args.runs, args.seed, cfg, fault_config(args))
    print(f"Results: {path}")
    if args.fail_on_violation:
        from .campaign import violated_runs
        bad = violated_runs(path)
        if bad:
            print(f"FAILED: {len(bad)}/{args.runs} runs violated an invariant (seeds "
                  + ", ".join(r["seed"] for r in bad) + ")")
            return 1
        print(f"OK: all {args.runs} runs held all seven invariants")
    return 0


def cmd_summarize(args) -> int:
    from .summarize import summarize
    print(summarize(args.csv))
    return 0


def cmd_verdict(args) -> int:
    """One GitHub Actions annotation line per campaign CSV (Step 23)."""
    from .campaign import annotation
    for path in args.csv:
        print(annotation(path))
    return 0


def cmd_metrics(args) -> int:
    print(f"Ledger metrics every {args.interval:g}s for {args.duration:g}s (from /actuator/prometheus)")
    metrics.watch(args.duration, args.interval)
    return 0


def cmd_bench(args) -> int:
    levels = [int(x) for x in args.levels.split(",")]
    out = Path(__file__).resolve().parents[1] / "results" / args.name / "bench.csv"
    results = []
    for name in args.scenario:
        scenario = bench.SCENARIOS[name]
        print(f"Scenario {name}: resetting stack, opening {scenario.accounts} accounts "
              f"(hot share {scenario.hot_share:.0%})")
        stack.reset()
        accounts = bench.setup_accounts(scenario.accounts)
        if args.jit_warmup > 0:
            # A freshly started JVM is still compiling its hot code; without
            # this the first level measured would look slow for that reason.
            print(f"  warming up the ledger: 16 clients for {args.jit_warmup:g}s (not measured)", flush=True)
            bench.run_level(scenario, accounts, 16, 0, args.jit_warmup, args.processes, args.seed + 1)
        for c in levels:
            r = bench.run_level(scenario, accounts, c, args.warmup, args.measure, args.processes, args.seed)
            print(bench.format_result(r), flush=True)
            results.append(r)
            bench.write_csv(out, results)      # after every level, so a crash keeps what was measured
    print(f"Results: {out}")
    return 0


def cmd_chart(args) -> int:
    rows = bench.read_csv(args.csv)
    chart.write(rows, args.out, args.subtitle)
    print(f"Chart: {args.out}")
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

    p = sub.add_parser("schedule", help="print the kill schedule a seed produces, without running it (Step 15)")
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--duration", type=float, default=LoadConfig().duration_s)
    add_fault_args(p)
    p.set_defaults(func=cmd_schedule)

    p = sub.add_parser("crash", help="one full run: reset, load + kills, recover, check (Step 15)")
    add_load_args(p)
    add_fault_args(p)
    p.add_argument("--max", type=int, default=5, help="max violations to print per invariant")
    p.set_defaults(func=cmd_crash)

    p = sub.add_parser("campaign", help="many crash runs, results to results/<name>/runs.csv (Step 16)")
    p.add_argument("--name", required=True, help="experiment name; results go to results/<name>/")
    p.add_argument("--runs", type=int, default=10)
    p.add_argument("--fail-on-violation", action="store_true",
                   help="exit with status 1 if any run violated an invariant (for CI, Step 23)")
    add_load_args(p)
    add_fault_args(p)
    p.set_defaults(func=cmd_campaign)

    p = sub.add_parser("summarize", help="Markdown summary of one or more campaign CSVs (Step 17)")
    p.add_argument("csv", type=Path, nargs="+")
    p.set_defaults(func=cmd_summarize)

    p = sub.add_parser("verdict", help="one GitHub Actions annotation per campaign CSV (Step 23)")
    p.add_argument("csv", type=Path, nargs="+")
    p.set_defaults(func=cmd_verdict)

    p = sub.add_parser("metrics", help="print live payments/s, rejections, p50/p99 and outbox backlog (Step 31)")
    p.add_argument("--duration", type=float, default=60, help="seconds to watch")
    p.add_argument("--interval", type=float, default=2, help="seconds between scrapes")
    p.set_defaults(func=cmd_metrics)

    p = sub.add_parser("bench", help="throughput and p50/p99 against concurrency, with bottleneck evidence (Step 32)")
    p.add_argument("--name", required=True, help="results go to results/<name>/bench.csv")
    p.add_argument("--scenario", nargs="+", choices=sorted(bench.SCENARIOS), default=["spread", "hot"])
    p.add_argument("--levels", default="1,2,4,8,16,32,64,128,256", help="comma-separated concurrency levels")
    p.add_argument("--warmup", type=float, default=3, help="seconds of load before measuring, per level")
    p.add_argument("--measure", type=float, default=12, help="measured seconds per level")
    p.add_argument("--processes", type=int, default=8, help="load-generator processes")
    p.add_argument("--jit-warmup", type=float, default=10,
                   help="seconds of unmeasured load after each reset, so the JVM is warm")
    p.add_argument("--seed", type=int, default=32)
    p.set_defaults(func=cmd_bench)

    p = sub.add_parser("chart", help="SVG chart of a bench CSV: throughput and p99 against concurrency (Step 32)")
    p.add_argument("csv", type=Path)
    p.add_argument("--out", type=Path, required=True)
    p.add_argument("--subtitle", default="")
    p.set_defaults(func=cmd_chart)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
