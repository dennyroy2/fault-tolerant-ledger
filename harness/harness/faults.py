"""Fault injector (Step 15).

While the load runs, kill services with SIGKILL at random moments and restart
them after a random downtime. The whole schedule is computed up front from
the seed, so a failing run can be replayed with exactly the same kills.
(The load's timing still varies a little between replays; what's reproducible
is *when* each service dies and for how long.)
"""

from __future__ import annotations

import asyncio
import random
import time
from dataclasses import asdict, dataclass

from . import config, stack


@dataclass
class FaultConfig:
    services: tuple[str, ...] = (config.LEDGER_SERVICE, config.NOTIFICATION_SERVICE)
    min_gap_s: float = 4.0    # time a service stays up between kills
    max_gap_s: float = 10.0
    min_down_s: float = 0.5   # time a killed service stays dead before restart
    max_down_s: float = 3.0


@dataclass(frozen=True)
class Kill:
    service: str
    at_s: float     # seconds after load starts
    down_s: float   # dead this long, then restarted


def schedule(seed: int, duration_s: float, cfg: FaultConfig = FaultConfig()) -> list[Kill]:
    """Deterministic kill schedule: same seed and settings, same kills."""
    kills = []
    for service in cfg.services:
        rng = random.Random(f"{seed}-faults-{service}")   # independent stream per service
        t = rng.uniform(cfg.min_gap_s, cfg.max_gap_s)
        while t < duration_s:
            down = rng.uniform(cfg.min_down_s, cfg.max_down_s)
            kills.append(Kill(service, round(t, 3), round(down, 3)))
            t += down + rng.uniform(cfg.min_gap_s, cfg.max_gap_s)
    return sorted(kills, key=lambda k: k.at_s)


async def inject(kills: list[Kill], t0: float, log: list[dict]) -> None:
    """Carry out a schedule. t0 is the time.monotonic() the load started at."""

    async def one_service(service_kills: list[Kill]) -> None:
        for k in service_kills:
            await asyncio.sleep(max(0.0, t0 + k.at_s - time.monotonic()))
            killed_at = time.monotonic() - t0
            await stack.kill(k.service)
            await asyncio.sleep(k.down_s)
            await stack.start(k.service)
            log.append({**asdict(k), "killed_at_s": round(killed_at, 3),
                        "restarted_at_s": round(time.monotonic() - t0, 3)})

    by_service: dict[str, list[Kill]] = {}
    for k in kills:
        by_service.setdefault(k.service, []).append(k)
    await asyncio.gather(*(one_service(ks) for ks in by_service.values()))
