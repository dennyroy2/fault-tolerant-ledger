"""Step 31: reading the ledger's Prometheus metrics (harness/metrics.py)."""

import httpx

from harness import metrics

SAMPLE = '''# HELP ledger_payments_total Payment requests by outcome
# TYPE ledger_payments_total counter
ledger_payments_total{application="ledger-service",outcome="completed",reason="none"} 120.0
ledger_payments_total{application="ledger-service",outcome="replayed",reason="none"} 4.0
ledger_payments_total{application="ledger-service",outcome="failed",reason="error"} 0.0
ledger_payments_total{application="ledger-service",outcome="rejected",reason="insufficient_funds"} 7.0
ledger_payments_total{application="ledger-service",outcome="rejected",reason="velocity_limit"} 2.0
ledger_payment_latency_seconds{application="ledger-service",quantile="0.5"} 0.0021
ledger_payment_latency_seconds{application="ledger-service",quantile="0.99"} 0.0312
ledger_payment_latency_seconds_count{application="ledger-service"} 133
ledger_outbox_backlog_events{application="ledger-service"} 15.0
ledger_outbox_oldest_age_seconds{application="ledger-service"} 0.4
http_server_requests_seconds_count{application="ledger-service",exception="none",method="POST",outcome="SUCCESS",status="201",uri="/payments"} 120
'''


def test_parse_reads_names_labels_and_values():
    s = metrics.parse(SAMPLE)
    key = ("ledger_outbox_backlog_events", frozenset({("application", "ledger-service")}))
    assert s[key] == 15.0
    assert metrics._get(s, "http_server_requests_seconds_count", uri="/payments", status="201") == 120


def test_parse_skips_comments_and_garbage():
    s = metrics.parse("# HELP x y\nnot a metric line\nx_total 3\n")
    assert s == {("x_total", frozenset()): 3.0}


def test_snapshot_picks_out_the_ledger_metrics():
    snap = metrics.Snapshot.from_samples(metrics.parse(SAMPLE), t=10.0)
    assert snap.completed == 120 and snap.replayed == 4 and snap.failed == 0
    assert snap.rejected == {"insufficient_funds": 7.0, "velocity_limit": 2.0}
    assert round(snap.p50_ms, 1) == 2.1 and round(snap.p99_ms, 1) == 31.2
    assert snap.backlog == 15 and snap.oldest_age_s == 0.4


def test_format_line_shows_rates_and_new_rejections():
    prev = metrics.Snapshot(t=0, completed=100, rejected={"insufficient_funds": 5.0})
    cur = metrics.Snapshot(t=2, completed=300, rejected={"insufficient_funds": 8.0, "velocity_limit": 0.0},
                           p50_ms=2.0, p99_ms=30.0, backlog=4, oldest_age_s=0.1)
    line = metrics.format_line(prev, cur, t0=0)
    assert "paid/s=  100.0" in line
    assert "p99=  30.0ms" in line
    assert "backlog=    4" in line
    assert "rejected: insufficient_funds=3" in line
    assert "velocity_limit" not in line          # no new ones


def test_format_line_after_a_restart_counts_from_zero():
    prev = metrics.Snapshot(t=0, completed=500)
    cur = metrics.Snapshot(t=2, completed=40)    # ledger restarted: counters reset
    assert "paid/s=   20.0" in metrics.format_line(prev, cur, t0=0)


def test_missing_values_print_as_na():
    line = metrics.format_line(metrics.Snapshot(t=0), metrics.Snapshot(t=1, backlog=float("nan")), t0=0)
    assert "p99=  n/a" in line and "backlog=  n/a" in line


def test_watch_scrapes_with_a_token_and_survives_the_ledger_being_down():
    calls = {"n": 0}

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.headers["Authorization"] == "Bearer t"
        calls["n"] += 1
        if calls["n"] == 2:
            raise httpx.ConnectError("killed")
        return httpx.Response(200, text=SAMPLE)

    class StaticToken(httpx.Auth):
        def auth_flow(self, request):
            request.headers["Authorization"] = "Bearer t"
            yield request

    now = {"t": 0.0}
    lines = []
    snaps = metrics.watch(duration_s=6, interval_s=2, base_url="http://ledger",
                          transport=httpx.MockTransport(handler), auth=StaticToken(),
                          clock=lambda: now["t"], sleep=lambda s: now.__setitem__("t", now["t"] + s),
                          out=lines.append)
    assert calls["n"] == 4
    assert len(snaps) == 3
    assert any("ledger unreachable" in line for line in lines)
