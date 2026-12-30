"""Step 32: the load-test helpers (harness/bench.py)."""

import random
from collections import Counter

from harness import bench


def test_percentile_is_nearest_rank():
    values = sorted(float(i) for i in range(1, 101))     # 1..100
    assert bench.percentile(values, 0.50) == 50
    assert bench.percentile(values, 0.99) == 99
    assert bench.percentile(values, 1.0) == 100
    assert bench.percentile([7.0], 0.99) == 7
    assert bench.percentile([], 0.5) == 0


def test_spread_scenario_never_pays_an_account_itself():
    rng = random.Random(1)
    accounts = list(range(1, 11))
    for _ in range(1000):
        frm, to = bench._pick(rng, accounts, 0.0)
        assert frm != to and frm in accounts and to in accounts


def test_hot_scenario_sends_most_payments_to_the_first_account():
    rng = random.Random(2)
    accounts = list(range(1, 1001))
    picks = [bench._pick(rng, accounts, 0.9) for _ in range(10_000)]
    to_hot = sum(1 for _, to in picks if to == 1)
    assert 0.89 < to_hot / len(picks) < 0.92               # 90% plus the hot account's random share
    assert all(frm != to for frm, to in picks)


def test_csv_round_trip(tmp_path):
    r = bench.LevelResult(scenario="hot", concurrency=8, seconds=10, ok=500, other=Counter({"500": 1}),
                          throughput=50.0, p50_ms=1.5, p99_ms=9.0, waits={"Lock:advisory": 3.5})
    path = tmp_path / "x" / "bench.csv"
    bench.write_csv(path, [r])
    [row] = bench.read_csv(path)
    assert row["scenario"] == "hot" and row["concurrency"] == "8" and row["p99_ms"] == "9.0"
    assert row["pg_waits"] == '{"Lock:advisory": 3.5}'


def test_format_result_names_the_top_waits_and_errors():
    r = bench.LevelResult(scenario="spread", concurrency=64, seconds=10, ok=1, other=Counter({"ReadTimeout": 2}),
                          throughput=1600.0, waits={"Lock:advisory": 6.5, "IO:WalSync": 0.7})
    line = bench.format_result(r)
    assert "c=64" in line and "1600.0/s" in line
    assert "Lock:advisory 6.5" in line and "ReadTimeout" in line


def test_chart_is_valid_svg_with_both_panels_and_series():
    import xml.etree.ElementTree as ET

    from harness import chart

    rows = [{"scenario": s, "concurrency": str(c), "throughput_per_s": str(t), "p99_ms": str(p)}
            for s, k in (("spread", 1.0), ("hot", 0.4))
            for c, t, p in ((1, 400 * k, 4), (2, 900 * k, 4), (4, 1800 * k, 5))]
    svg = chart.render(rows, "test")
    root = ET.fromstring(svg)                       # well-formed
    text = " ".join(t.text or "" for t in root.iter("{http://www.w3.org/2000/svg}text"))
    assert "Throughput" in text and "p99 latency" in text
    assert "spread 1,800" in text and "hot 720" in text      # direct end labels
    assert "hot account (90% to one)" in text              # legend
    assert len(list(root.iter("{http://www.w3.org/2000/svg}path"))) == 4   # 2 series x 2 panels
    assert "prefers-color-scheme: dark" in svg


def test_axis_ticks_are_round():
    from harness.chart import _axis
    assert _axis(3188) == (4000, [0, 1000, 2000, 3000, 4000])
    assert _axis(6.3) == (8, [0, 2, 4, 6, 8])
