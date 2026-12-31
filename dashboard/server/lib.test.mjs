// Step 34: node --test server/
import assert from "node:assert/strict";
import { test } from "node:test";

import {
  ledgerRequestFor, parseCsv, parsePrometheus, summarizeBench, summarizeCrashRuns, summarizeMetrics,
} from "./lib.mjs";

const q = (s) => new URLSearchParams(s);

test("only the allowlisted ledger GETs are reachable", () => {
  assert.equal(ledgerRequestFor("/api/payments/recent", q("")), "/payments/recent?limit=20");
  assert.equal(ledgerRequestFor("/api/payments/recent", q("limit=50")), "/payments/recent?limit=50");
  assert.equal(ledgerRequestFor("/api/reconciliation/latest", q("")), "/reconciliation/runs/latest");
  assert.equal(ledgerRequestFor("/api/metrics", q("")), "/actuator/prometheus");
  for (const path of ["/api/reconciliation/runs", "/api/audit/verification", "/api/accounts/1",
    "/api/payments", "/api/../payments", "/api/actuator/prometheus"]) {
    assert.equal(ledgerRequestFor(path, q("")), null, path);
  }
});

test("the limit can't be used to smuggle anything into the ledger URL", () => {
  for (const bad of ["0", "101", "-1", "abc", "20&x=1", "1e2", " 20", "1000"]) {
    assert.equal(ledgerRequestFor("/api/payments/recent", q(`limit=${encodeURIComponent(bad)}`)), null, bad);
  }
});

const PROMETHEUS = `# HELP ledger_payments_total Payment requests by outcome
# TYPE ledger_payments_total counter
ledger_payments_total{application="ledger-service",outcome="completed",reason="none"} 526.0
ledger_payments_total{application="ledger-service",outcome="replayed",reason="none"} 30.0
ledger_payments_total{application="ledger-service",outcome="failed",reason="error"} 1.0
ledger_payments_total{application="ledger-service",outcome="rejected",reason="insufficient_funds"} 7.0
ledger_payments_total{application="ledger-service",outcome="rejected",reason="velocity_limit"} 12.0
ledger_payments_total{application="ledger-service",outcome="rejected",reason="daily_limit"} 0.0
ledger_payment_latency_seconds{application="ledger-service",quantile="0.5"} 0.0021
ledger_payment_latency_seconds{application="ledger-service",quantile="0.99"} 0.0125
ledger_outbox_backlog_events{application="ledger-service"} 3.0
ledger_outbox_oldest_age_seconds{application="ledger-service"} 1.5
ledger_reconciliation_mismatches{application="ledger-service"} 0.0
http_server_requests_seconds_bucket{uri="/a\\"b",le="+Inf"} 4
`;

test("parses Micrometer's Prometheus text, including escaped quotes and +Inf", () => {
  const samples = parsePrometheus(PROMETHEUS);
  assert.equal(samples.length, 12);
  const last = samples.at(-1);
  assert.deepEqual(last.labels, { uri: '/a"b', le: "+Inf" });
  assert.equal(last.value, 4);
});

test("summarizes outcomes, rejections by reason (largest first), p99 and the outbox", () => {
  const m = summarizeMetrics(parsePrometheus(PROMETHEUS));
  assert.equal(m.completed, 526);
  assert.equal(m.replayed, 30);
  assert.equal(m.failed, 1);
  assert.equal(m.rejected, 19);
  assert.deepEqual(m.rejections.map((r) => r.reason), ["velocity_limit", "insufficient_funds", "daily_limit"]);
  assert.equal(m.p99Ms, 12.5);
  assert.equal(m.outboxBacklog, 3);
  assert.equal(m.outboxOldestSeconds, 1.5);
  assert.equal(m.reconciliationMismatches, 0);
});

test("missing metrics are null, not zero", () => {
  const m = summarizeMetrics([]);
  assert.equal(m.p99Ms, null);
  assert.equal(m.outboxBacklog, null);
  assert.equal(m.completed, 0);
});

test("summarizes a crash experiment's runs.csv", () => {
  const rows = parseCsv("run,kills_ledger,kills_notification,payments,violations_total\n" +
    "1,2,3,100,0\n2,1,1,50,4\n");
  const s = summarizeCrashRuns({ dir: "x", label: "x", version: "v1" }, rows);
  assert.deepEqual(
    { runs: s.runs, kills: s.kills, payments: s.payments, violations: s.violations, bad: s.runsWithViolations },
    { runs: 2, kills: 7, payments: 150, violations: 4, bad: 1 });
});

test("the best load-test level per scenario", () => {
  const rows = parseCsv("scenario,concurrency,throughput_per_s,p50_ms,p99_ms\n" +
    "spread,8,2567.4,2,7.9\nspread,16,2988.1,4,12\nspread,32,2900,9,30\nhot,8,2313,3,10\n");
  assert.deepEqual(summarizeBench(rows), [
    { scenario: "spread", concurrency: 16, throughputPerS: 2988.1, p99Ms: 12 },
    { scenario: "hot", concurrency: 8, throughputPerS: 2313, p99Ms: 10 },
  ]);
});
