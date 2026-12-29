"""Step 15: the kill schedule is reproducible from its seed."""

from harness.faults import FaultConfig, schedule


def test_same_seed_same_schedule():
    assert schedule(42, 60) == schedule(42, 60)


def test_different_seed_different_schedule():
    assert schedule(42, 60) != schedule(43, 60)


def test_kills_stay_inside_the_run_and_never_overlap_per_service():
    cfg = FaultConfig()
    kills = schedule(7, 120, cfg)
    assert kills and all(0 < k.at_s < 120 for k in kills)
    for service in cfg.services:
        mine = [k for k in kills if k.service == service]
        for prev, nxt in zip(mine, mine[1:]):
            assert nxt.at_s >= prev.at_s + prev.down_s + cfg.min_gap_s   # restarted and up before next kill
        assert all(cfg.min_down_s <= k.down_s <= cfg.max_down_s for k in mine)


def test_each_service_has_its_own_stream():
    """Killing only the ledger must give the same ledger kills as killing both."""
    both = [k for k in schedule(5, 60) if k.service == "ledger-service"]
    ledger_only = schedule(5, 60, FaultConfig(services=("ledger-service",)))
    assert both == ledger_only
