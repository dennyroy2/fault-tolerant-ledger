"""Step 23: `campaign --fail-on-violation` turns a violated invariant into a failing exit code."""

import csv

import pytest

from harness import __main__ as cli
from harness import campaign
from harness.campaign import COLUMNS, violated_runs


def write_csv(path, violations_per_run):
    with path.open("w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=COLUMNS, restval=0)
        w.writeheader()
        for n, v in enumerate(violations_per_run, start=1):
            w.writerow({"run": n, "seed": 100 + n, "experiment": "t", "violations_total": v, "notes": ""})


def test_violated_runs_picks_out_the_runs_with_any_violation(tmp_path):
    path = tmp_path / "runs.csv"
    write_csv(path, [0, 3, 0, 1])
    assert [r["seed"] for r in violated_runs(path)] == ["102", "104"]


@pytest.mark.parametrize("violations, flag, exit_code", [
    ([0, 0, 0], True, 0),    # clean campaign: green
    ([0, 2, 0], True, 1),    # one bad run: red
    ([0, 2, 0], False, 0),   # without the flag a campaign only records, as before
])
def test_exit_code(tmp_path, monkeypatch, capsys, violations, flag, exit_code):
    path = tmp_path / "runs.csv"

    def fake_run_campaign(name, runs, seed, load_cfg, fault_cfg):
        write_csv(path, violations)
        return path

    monkeypatch.setattr(campaign, "run_campaign", fake_run_campaign)
    argv = ["campaign", "--name", "t", "--runs", str(len(violations))] + (["--fail-on-violation"] if flag else [])
    assert cli.main(argv) == exit_code
    if flag and exit_code:
        assert "FAILED: 1/3 runs violated an invariant (seeds 102)" in capsys.readouterr().out


def test_annotation(tmp_path):
    from harness.campaign import annotation
    (tmp_path / "clean").mkdir(); (tmp_path / "bad").mkdir()
    write_csv(tmp_path / "clean" / "runs.csv", [0, 0])
    assert annotation(tmp_path / "clean" / "runs.csv") == "::notice title=clean::all 2 runs held all seven invariants"

    bad = tmp_path / "bad" / "runs.csv"
    with bad.open("w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=COLUMNS, restval=0)
        w.writeheader()
        w.writerow({"run": 1, "seed": 7, "violations_total": 4, "inv2": 3, "inv1": 1, "notes": ""})
        w.writerow({"run": 2, "seed": 8, "violations_total": 0, "notes": ""})
    msg = annotation(bad)
    assert msg.startswith("::error title=bad::1/2 runs violated invariants (1. ")
    assert " in 1, 2. " in msg and msg.endswith("seeds 7")

    assert annotation(tmp_path / "missing" / "runs.csv").startswith("::error title=missing::no results")
