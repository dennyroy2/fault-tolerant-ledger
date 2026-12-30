"""Load test: throughput and latency as concurrency rises (Step 32).

For each concurrency level, `c` closed-loop clients send payments as fast as
the ledger answers (each sends its next payment when the last one returns),
first for a warm-up, then for a measured window. The clients are spread over
several processes so the load generator isn't the bottleneck; its own CPU use
is recorded to show that.

While each level runs, a sampler records where the time goes:

* what every active PostgreSQL session is waiting on (pg_stat_activity
  wait_event), e.g. "Lock:advisory" or "Lock:transactionid";
* the ledger's connection pool: connections in use and threads waiting for
  one (from /actuator/prometheus, Step 31);
* CPU of the ledger and PostgreSQL containers (docker stats).

Two scenarios:

* spread: payments between random pairs of many accounts (little contention);
* hot:    most payments go to ONE account, so they all need its row lock.
"""

from __future__ import annotations

import asyncio
import csv
import json
import math
import multiprocessing as mp
import random
import resource
import subprocess
import threading
import time
from collections import Counter
from dataclasses import asdict, dataclass, field
from pathlib import Path

import httpx
import psycopg

from . import config
from .auth import ClientCredentials
from .metrics import _get, parse


@dataclass
class Scenario:
    name: str
    accounts: int = 1000
    hot_share: float = 0.0     # fraction of payments whose receiver is the hot account


SCENARIOS = {
    "spread": Scenario("spread", accounts=1000, hot_share=0.0),
    "hot": Scenario("hot", accounts=1000, hot_share=0.9),
}


@dataclass
class LevelResult:
    scenario: str
    concurrency: int
    seconds: float
    ok: int                    # 201s in the measured window
    other: Counter = field(default_factory=Counter)   # other statuses / errors
    throughput: float = 0.0    # 201s per second
    p50_ms: float = 0.0
    p99_ms: float = 0.0
    client_cpu: float = 0.0    # load-generator CPU seconds per wall second (1.0 = one core)
    ledger_cpu: float = 0.0    # docker stats %, 100 = one core
    postgres_cpu: float = 0.0
    pool_active: float = 0.0   # mean Hikari connections in use
    pool_pending: float = 0.0  # mean threads waiting for a connection
    waits: dict = field(default_factory=dict)   # mean sessions per wait event


def percentile(sorted_values: list[float], q: float) -> float:
    """Nearest-rank percentile of an already sorted list (0 if empty)."""
    if not sorted_values:
        return 0.0
    k = max(0, min(len(sorted_values) - 1, math.ceil(q * len(sorted_values)) - 1))
    return sorted_values[k]


# ---- load generator (runs in worker processes) ----------------------------

def _pick(rng: random.Random, accounts: list[int], hot_share: float) -> tuple[int, int]:
    hot = accounts[0]
    if hot_share and rng.random() < hot_share:
        return rng.choice(accounts[1:]), hot
    frm, to = rng.sample(accounts, 2)
    return frm, to


async def _worker_main(n_clients: int, accounts: list[int], hot_share: float, warmup_s: float,
                       measure_s: float, seed: int, base_url: str) -> dict:
    latencies: list[float] = []
    other: Counter = Counter()
    ok = 0
    limits = httpx.Limits(max_connections=n_clients, max_keepalive_connections=n_clients)
    async with httpx.AsyncClient(base_url=base_url, limits=limits, auth=ClientCredentials(),
                                 timeout=30) as client:
        await client.get("/actuator/health")          # fetch the token before the clock starts
        start = time.monotonic()
        measure_from = start + warmup_s
        stop_at = measure_from + measure_s

        async def one(cid: int) -> None:
            nonlocal ok
            rng = random.Random(f"{seed}-{cid}")
            seq = 0
            while True:
                now = time.monotonic()
                if now >= stop_at:
                    return
                seq += 1
                frm, to = _pick(rng, accounts, hot_share)
                body = {"requestId": f"b{seed}-{cid}-{seq}", "fromAccountId": frm, "toAccountId": to,
                        "amount": 1}
                t = time.monotonic()
                try:
                    r = await client.post("/payments", json=body)
                    status = r.status_code
                except httpx.HTTPError as e:
                    status = type(e).__name__
                done = time.monotonic()
                if t >= measure_from and done <= stop_at:
                    if status == 201:
                        ok += 1
                        latencies.append((done - t) * 1000)
                    else:
                        other[str(status)] += 1

        await asyncio.gather(*(one(i) for i in range(n_clients)))
    return {"ok": ok, "latencies": latencies, "other": dict(other)}


def _worker(args) -> dict:
    return asyncio.run(_worker_main(*args))


# ---- evidence sampler (main process) --------------------------------------

class Sampler:
    """Samples PostgreSQL waits and the connection pool every `interval_s`; docker stats once."""

    def __init__(self, interval_s: float = 0.25, base_url: str = config.LEDGER_URL):
        self.interval_s = interval_s
        self.base_url = base_url
        self.waits: Counter = Counter()
        self.samples = 0
        self.pool_active: list[float] = []
        self.pool_pending: list[float] = []
        self.cpu: dict[str, float] = {}
        self._stop = threading.Event()

    def _sample_loop(self) -> None:
        with psycopg.connect(config.PG_DSN, autocommit=True) as conn, \
                httpx.Client(base_url=self.base_url, auth=ClientCredentials(), timeout=5) as http:
            while not self._stop.is_set():
                rows = conn.execute("""
                    SELECT coalesce(wait_event_type || ':' || wait_event, 'CPU (not waiting)'), count(*)
                    FROM pg_stat_activity
                    WHERE datname = 'ledger' AND state = 'active' AND pid <> pg_backend_pid()
                      AND backend_type = 'client backend'
                    GROUP BY 1
                    """).fetchall()
                for event, n in rows:
                    self.waits[event] += n
                self.samples += 1
                try:
                    s = parse(http.get("/actuator/prometheus").text)
                    self.pool_active.append(_get(s, "hikaricp_connections_active") or 0)
                    self.pool_pending.append(_get(s, "hikaricp_connections_pending") or 0)
                except httpx.HTTPError:
                    pass
                self._stop.wait(self.interval_s)

    def _docker_stats(self) -> None:
        out = subprocess.run(
            ["docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}}"],
            capture_output=True, text=True).stdout
        for line in out.splitlines():
            name, _, pct = line.rpartition(" ")
            for svc in ("ledger-service", "postgres"):
                if svc in name and "notification" not in name:
                    self.cpu[svc] = float(pct.rstrip("%") or 0)

    def __enter__(self):
        self._thread = threading.Thread(target=self._sample_loop, daemon=True)
        self._thread.start()
        return self

    def take_cpu_now(self) -> None:
        self._docker_stats()

    def __exit__(self, *exc):
        self._stop.set()
        self._thread.join()

    def mean_waits(self) -> dict[str, float]:
        return {k: round(v / max(self.samples, 1), 2) for k, v in self.waits.most_common()}


# ---- driver ----------------------------------------------------------------

def setup_accounts(n: int, balance: int = 10_000_000_000) -> list[int]:
    """Opens n accounts (owned by the harness client) with plenty of money."""
    with httpx.Client(base_url=config.LEDGER_URL, auth=ClientCredentials(), timeout=30) as c:
        return [c.post("/accounts", json={"openingBalance": balance}).raise_for_status().json()["id"]
                for _ in range(n)]


def run_level(scenario: Scenario, accounts: list[int], concurrency: int, warmup_s: float,
              measure_s: float, processes: int, seed: int) -> LevelResult:
    procs = max(1, min(processes, concurrency))
    shares = [concurrency // procs + (1 if i < concurrency % procs else 0) for i in range(procs)]
    args = [(n, accounts, scenario.hot_share, warmup_s, measure_s, seed * 1000 + i, config.LEDGER_URL)
            for i, n in enumerate(shares)]
    before = resource.getrusage(resource.RUSAGE_CHILDREN)
    ctx = mp.get_context("spawn")
    with ctx.Pool(procs) as pool:
        pending = pool.map_async(_worker, args)
        time.sleep(warmup_s)
        with Sampler() as sampler:
            time.sleep(measure_s / 2)
            sampler.take_cpu_now()            # docker stats takes ~2 s; once, mid-window
            remaining = measure_s / 2 - 2
            if remaining > 0:
                time.sleep(remaining)
        parts = pending.get()
    after = resource.getrusage(resource.RUSAGE_CHILDREN)

    latencies = sorted(x for p in parts for x in p["latencies"])
    other: Counter = Counter()
    for p in parts:
        other.update(p["other"])
    ok = sum(p["ok"] for p in parts)
    client_cpu = ((after.ru_utime - before.ru_utime) + (after.ru_stime - before.ru_stime)) / (warmup_s + measure_s)
    mean = lambda xs: round(sum(xs) / len(xs), 2) if xs else 0.0
    return LevelResult(
        scenario=scenario.name, concurrency=concurrency, seconds=measure_s, ok=ok, other=other,
        throughput=round(ok / measure_s, 1),
        p50_ms=round(percentile(latencies, 0.50), 2), p99_ms=round(percentile(latencies, 0.99), 2),
        client_cpu=round(client_cpu, 2),
        ledger_cpu=sampler.cpu.get("ledger-service", 0.0), postgres_cpu=sampler.cpu.get("postgres", 0.0),
        pool_active=mean(sampler.pool_active), pool_pending=mean(sampler.pool_pending),
        waits=sampler.mean_waits())


def format_result(r: LevelResult) -> str:
    top = ", ".join(f"{k} {v}" for k, v in list(r.waits.items())[:3])
    errors = f"  other={dict(r.other)}" if r.other else ""
    return (f"  {r.scenario:6} c={r.concurrency:<4} {r.throughput:7.1f}/s  p50={r.p50_ms:7.1f}ms  "
            f"p99={r.p99_ms:7.1f}ms  pool={r.pool_active:4.1f} active/{r.pool_pending:5.1f} waiting  "
            f"cpu ledger={r.ledger_cpu:5.0f}% pg={r.postgres_cpu:4.0f}% client={r.client_cpu * 100:4.0f}%  "
            f"waits: {top}{errors}")


def write_csv(path: Path, results: list[LevelResult]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["scenario", "concurrency", "throughput_per_s", "p50_ms", "p99_ms", "ok", "other",
                    "ledger_cpu_pct", "postgres_cpu_pct", "client_cpu_cores", "pool_active", "pool_pending",
                    "pg_waits"])
        for r in results:
            w.writerow([r.scenario, r.concurrency, r.throughput, r.p50_ms, r.p99_ms, r.ok,
                        json.dumps(dict(r.other)), r.ledger_cpu, r.postgres_cpu, r.client_cpu,
                        r.pool_active, r.pool_pending, json.dumps(r.waits)])


def read_csv(path: Path) -> list[dict]:
    with path.open() as f:
        return list(csv.DictReader(f))


def results_json(results: list[LevelResult]) -> str:
    return json.dumps([asdict(r) for r in results], indent=2, default=dict)
