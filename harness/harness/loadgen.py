"""Load generator (Step 14).

Many concurrent clients send payments between a pool of accounts, behaving
like real clients do:

* some deliberately send the same request (same request ID) twice at once,
  like a double-clicked "Pay" button or a duplicated message;
* on a timeout, connection error or 5xx they retry with the SAME request ID,
  because they can't know whether the first attempt went through.

Every response is written to a JSONL log. Each 201 is an acknowledgement: the
client was told the payment succeeded, and the checker later verifies every
acknowledged payment exists (invariant 2).
"""

from __future__ import annotations

import asyncio
import json
import random
import time
from dataclasses import asdict, dataclass, field
from pathlib import Path

import httpx

from . import config
from .auth import ClientCredentials
from .checker import Ack


@dataclass
class LoadConfig:
    concurrency: int = 50          # simultaneous clients
    duration_s: float = 30         # how long clients keep starting new payments
    accounts: int = 10             # size of the account pool (small = more contention)
    opening_balance: int = 100_000 # cents per account
    max_amount: int = 5_000        # cents; each payment is 1..max_amount
    duplicate_rate: float = 0.05   # fraction of payments sent twice concurrently
    request_timeout_s: float = 2.0
    max_attempts: int = 30         # per request, including retries
    seed: int = 1


@dataclass
class LoadStats:
    requests: int = 0          # logical payments the clients wanted to make
    duplicate_sends: int = 0   # of those, sent twice on purpose
    attempts: int = 0          # HTTP calls including retries
    acked: int = 0             # 201 responses
    rejected: int = 0          # 4xx responses (e.g. insufficient funds)
    gave_up: int = 0           # ran out of attempts
    retries: int = 0
    timeouts: int = 0
    connection_errors: int = 0
    server_errors: int = 0     # 5xx
    status_counts: dict[str, int] = field(default_factory=dict)


async def create_accounts(client: httpx.AsyncClient, n: int, opening_balance: int) -> list[int]:
    ids = []
    for i in range(n):
        # Owned by the "harness" OAuth2 client, whose token opens them (Step 25),
        # so every simulated client may send from any of them.
        r = await client.post("/accounts", json={"openingBalance": opening_balance})
        r.raise_for_status()
        ids.append(r.json()["id"])
    return ids


class _Run:
    def __init__(self, cfg: LoadConfig, account_ids: list[int], log_path: Path):
        self.cfg = cfg
        self.accounts = account_ids
        self.stats = LoadStats()
        self.log = log_path.open("w")
        self.t0 = time.monotonic()

    def record(self, **rec) -> None:
        rec["t"] = round(time.monotonic() - self.t0, 3)
        self.log.write(json.dumps(rec) + "\n")

    async def send(self, client: httpx.AsyncClient, cid: int, body: dict, kind: str) -> None:
        s, cfg = self.stats, self.cfg
        backoff = 0.05
        for attempt in range(1, cfg.max_attempts + 1):
            s.attempts += 1
            if attempt > 1:
                s.retries += 1
            try:
                r = await client.post("/payments", json=body, timeout=cfg.request_timeout_s)
            except httpx.TimeoutException:
                s.timeouts += 1
                outcome = "timeout"
            except httpx.TransportError:
                s.connection_errors += 1
                outcome = "connection_error"
            else:
                s.status_counts[str(r.status_code)] = s.status_counts.get(str(r.status_code), 0) + 1
                if r.status_code == 201:
                    s.acked += 1
                    self.record(client=cid, request_id=body["requestId"], kind=kind, attempt=attempt,
                                status=201, payment_id=r.json()["id"], **_money(body))
                    return
                if 400 <= r.status_code < 500:
                    s.rejected += 1
                    self.record(client=cid, request_id=body["requestId"], kind=kind, attempt=attempt,
                                status=r.status_code, **_money(body))
                    return
                s.server_errors += 1
                outcome = f"http_{r.status_code}"
            # Unknown outcome: retry with the same request ID after a backoff.
            await asyncio.sleep(backoff)
            backoff = min(backoff * 2, 1.0)
        s.gave_up += 1
        self.record(client=cid, request_id=body["requestId"], kind=kind, attempt=cfg.max_attempts,
                    status=None, outcome=f"gave_up_after_{outcome}", **_money(body))

    async def client_loop(self, client: httpx.AsyncClient, cid: int, stop_at: float) -> None:
        cfg = self.cfg
        rng = random.Random(f"{cfg.seed}-client-{cid}")
        seq = 0
        while time.monotonic() < stop_at:
            seq += 1
            frm, to = rng.sample(self.accounts, 2)
            body = {"requestId": f"s{cfg.seed}-c{cid}-{seq}", "fromAccountId": frm, "toAccountId": to,
                    "amount": rng.randint(1, cfg.max_amount)}
            self.stats.requests += 1
            if rng.random() < cfg.duplicate_rate:
                self.stats.duplicate_sends += 1
                await asyncio.gather(self.send(client, cid, body, "duplicate"),
                                     self.send(client, cid, dict(body), "duplicate"))
            else:
                await self.send(client, cid, body, "single")


async def run_load(cfg: LoadConfig, account_ids: list[int], log_path: Path,
                   base_url: str = config.LEDGER_URL,
                   transport: httpx.AsyncBaseTransport | None = None,
                   auth: httpx.Auth | None = None) -> LoadStats:
    """Run cfg.concurrency clients for cfg.duration_s; in-flight requests finish (with retries) after."""
    log_path.parent.mkdir(parents=True, exist_ok=True)
    run = _Run(cfg, account_ids, log_path)
    limits = httpx.Limits(max_connections=cfg.concurrency * 2, max_keepalive_connections=cfg.concurrency * 2)
    # Step 24: every request carries the harness's access token (auth.py).
    # All simulated clients share the one OAuth2 client "harness"; their
    # request ids are unique ("s<seed>-c<client>-<n>"), so idempotency keys
    # still never collide between them.
    auth = auth if auth is not None else ClientCredentials()
    async with httpx.AsyncClient(base_url=base_url, limits=limits, transport=transport, auth=auth) as client:
        stop_at = time.monotonic() + cfg.duration_s
        try:
            await asyncio.gather(*(run.client_loop(client, i, stop_at) for i in range(cfg.concurrency)))
        finally:
            run.log.close()
    return run.stats


def _money(body: dict) -> dict:
    return {"from": body["fromAccountId"], "to": body["toAccountId"], "amount": body["amount"]}


def stats_dict(stats: LoadStats) -> dict:
    return asdict(stats)


def load_acks(path: Path) -> list[Ack]:
    """Read an ack log back: every 201 the clients received."""
    acks = []
    for line in path.read_text().splitlines():
        rec = json.loads(line)
        if rec.get("status") == 201:
            acks.append(Ack(rec["request_id"], int(rec["payment_id"])))
    return acks
