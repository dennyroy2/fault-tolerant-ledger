"""Live ledger metrics (Step 31).

Scrapes the ledger's /actuator/prometheus endpoint (needs the metrics:read
scope, which the harness client has) and turns it into one line every few
seconds: payments per second, rejections by reason, p50/p99 latency, and the
outbox backlog. Run it next to a load or crash run:

    python -m harness metrics --duration 60
"""

from __future__ import annotations

import re
import time
from dataclasses import dataclass, field

import httpx

from . import config
from .auth import ClientCredentials

_LINE = re.compile(r'^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\{(.*)\})?\s+(\S+)')
_LABEL = re.compile(r'([a-zA-Z_][a-zA-Z0-9_]*)="((?:[^"\\]|\\.)*)"')

Samples = dict[tuple[str, frozenset], float]


def parse(text: str) -> Samples:
    """Prometheus text format -> {(metric name, frozenset of (label, value)): value}."""
    samples: Samples = {}
    for line in text.splitlines():
        if not line or line.startswith("#"):
            continue
        m = _LINE.match(line)
        if not m:
            continue
        name, labels, value = m.groups()
        try:
            v = float(value)
        except ValueError:
            continue
        samples[(name, frozenset(_LABEL.findall(labels or "")))] = v
    return samples


def _get(samples: Samples, name: str, **labels: str) -> float | None:
    """The one sample of `name` whose labels include `labels`, or the sum if several match."""
    want = set(labels.items())
    found = [v for (n, ls), v in samples.items() if n == name and want <= ls]
    return sum(found) if found else None


@dataclass
class Snapshot:
    t: float
    completed: float = 0
    replayed: float = 0
    failed: float = 0
    rejected: dict[str, float] = field(default_factory=dict)
    p50_ms: float | None = None
    p99_ms: float | None = None
    backlog: float | None = None
    oldest_age_s: float | None = None

    @classmethod
    def from_samples(cls, samples: Samples, t: float) -> "Snapshot":
        def ms(q):
            v = _get(samples, "ledger_payment_latency_seconds", quantile=q)
            return None if v is None else v * 1000

        rejected = {}
        for (n, ls), v in samples.items():
            labels = dict(ls)
            if n == "ledger_payments_total" and labels.get("outcome") == "rejected":
                rejected[labels["reason"]] = v
        return cls(
            t=t,
            completed=_get(samples, "ledger_payments_total", outcome="completed") or 0,
            replayed=_get(samples, "ledger_payments_total", outcome="replayed") or 0,
            failed=_get(samples, "ledger_payments_total", outcome="failed") or 0,
            rejected=rejected,
            p50_ms=ms("0.5"),
            p99_ms=ms("0.99"),
            backlog=_get(samples, "ledger_outbox_backlog_events"),
            oldest_age_s=_get(samples, "ledger_outbox_oldest_age_seconds"),
        )


def _num(v: float | None, fmt: str) -> str:
    return "  n/a" if v is None or v != v else format(v, fmt)   # v != v: NaN


def format_line(prev: Snapshot, cur: Snapshot, t0: float) -> str:
    """One line describing what happened between two snapshots."""
    dt = max(cur.t - prev.t, 1e-9)
    paid = (cur.completed - prev.completed) / dt
    # A counter that went down means the ledger restarted (the harness kills
    # it); count from zero instead of printing a negative rate.
    if paid < 0:
        paid = cur.completed / dt
    rejections = []
    for reason in sorted(cur.rejected):
        d = cur.rejected[reason] - prev.rejected.get(reason, 0)
        if d < 0:
            d = cur.rejected[reason]
        if d:
            rejections.append(f"{reason}={d:.0f}")
    return (f"t={cur.t - t0:6.1f}s  paid/s={paid:7.1f}  p50={_num(cur.p50_ms, '6.1f')}ms  "
            f"p99={_num(cur.p99_ms, '6.1f')}ms  backlog={_num(cur.backlog, '5.0f')}  "
            f"oldest={_num(cur.oldest_age_s, '5.1f')}s  rejected: {', '.join(rejections) or '-'}")


def scrape(client: httpx.Client) -> Samples:
    r = client.get("/actuator/prometheus", timeout=2)
    r.raise_for_status()
    return parse(r.text)


def watch(duration_s: float, interval_s: float = 2.0, base_url: str = config.LEDGER_URL,
          transport: httpx.BaseTransport | None = None, auth: httpx.Auth | None = None,
          clock=time.monotonic, sleep=time.sleep, out=print) -> list[Snapshot]:
    """Prints a line every interval_s for duration_s. A failed scrape (ledger down) prints and carries on."""
    snaps: list[Snapshot] = []
    auth = auth if auth is not None else ClientCredentials()
    with httpx.Client(base_url=base_url, transport=transport, auth=auth) as client:
        t0 = clock()
        prev = None
        while clock() - t0 <= duration_s:
            try:
                cur = Snapshot.from_samples(scrape(client), clock())
            except (httpx.HTTPError, httpx.TransportError) as e:
                out(f"t={clock() - t0:6.1f}s  ledger unreachable ({type(e).__name__})")
                prev = None
            else:
                if prev is not None:
                    out(format_line(prev, cur, t0))
                snaps.append(cur)
                prev = cur
            sleep(interval_s)
    return snaps
