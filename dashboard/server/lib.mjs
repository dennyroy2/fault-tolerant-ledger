// Step 34: the pure parts of the dashboard server, so they can be tested
// without a network: the route allowlist, the Prometheus text parser and the
// harness results summary.

/**
 * The only ledger calls the dashboard can make. Each maps a dashboard path to
 * one GET on the ledger. Anything else under /api is a 404, and nothing but
 * GET ever leaves this server, so the dashboard stays read-only even though
 * its client holds audit:read (which would also allow POST /reconciliation/runs).
 */
export function ledgerRequestFor(pathname, searchParams) {
  switch (pathname) {
    case "/api/payments/recent": {
      const raw = searchParams.get("limit") ?? "20";
      if (!/^\d{1,3}$/.test(raw)) return null;
      const limit = Number(raw);
      if (limit < 1 || limit > 100) return null;
      return `/payments/recent?limit=${limit}`;
    }
    case "/api/reconciliation/latest":
      return "/reconciliation/runs/latest";
    case "/api/metrics":
      return "/actuator/prometheus";
    default:
      return null;
  }
}

/**
 * Parses Prometheus text exposition into [{ name, labels, value }].
 * Handles what Micrometer writes: comments, labels with escaped quotes,
 * and values like 12.0, NaN and +Inf.
 */
export function parsePrometheus(text) {
  const samples = [];
  for (const line of text.split("\n")) {
    if (!line || line.startsWith("#")) continue;
    const m = /^([a-zA-Z_:][a-zA-Z0-9_:]*)(\{(.*)\})?\s+(\S+)/.exec(line);
    if (!m) continue;
    const labels = {};
    const labelRe = /([a-zA-Z_][a-zA-Z0-9_]*)="((?:[^"\\]|\\.)*)"/g;
    for (let l; (l = labelRe.exec(m[3] ?? "")); ) {
      labels[l[1]] = l[2].replace(/\\(.)/g, (_, c) => (c === "n" ? "\n" : c));
    }
    samples.push({ name: m[1], labels, value: Number(m[4]) });
  }
  return samples;
}

/**
 * The few numbers the dashboard shows, from the ledger's Prometheus output.
 * Counters are since the ledger last started (Step 31, D27).
 */
export function summarizeMetrics(samples) {
  const one = (name, labels = {}) =>
    samples.find(
      (s) => s.name === name && Object.entries(labels).every(([k, v]) => s.labels[k] === v),
    )?.value ?? null;
  const payments = samples.filter((s) => s.name === "ledger_payments_total");
  const count = (outcome) =>
    payments.filter((s) => s.labels.outcome === outcome).reduce((sum, s) => sum + s.value, 0);
  const rejections = payments
    .filter((s) => s.labels.outcome === "rejected")
    .map((s) => ({ reason: s.labels.reason, count: s.value }))
    .sort((a, b) => b.count - a.count || a.reason.localeCompare(b.reason));
  const p99 = one("ledger_payment_latency_seconds", { quantile: "0.99" });
  return {
    completed: count("completed"),
    replayed: count("replayed"),
    rejected: count("rejected"),
    failed: count("failed"),
    rejections,
    p99Ms: p99 === null || Number.isNaN(p99) ? null : p99 * 1000,
    outboxBacklog: one("ledger_outbox_backlog_events"),
    outboxOldestSeconds: one("ledger_outbox_oldest_age_seconds"),
    reconciliationMismatches: one("ledger_reconciliation_mismatches"),
  };
}

/** A CSV with a header row and no quoted commas (what the harness writes) to objects. */
export function parseCsv(text) {
  const lines = text.trim().split("\n").filter(Boolean);
  if (lines.length < 2) return [];
  const header = lines[0].split(",");
  return lines.slice(1).map((line) => {
    const cells = line.split(",");
    return Object.fromEntries(header.map((h, i) => [h, cells[i] ?? ""]));
  });
}

/**
 * The crash experiments the README reports, in its order: v1 (before the
 * fixes) and the final v2 campaign. Each is a directory of harness results
 * with a runs.csv (Steps 17, 22).
 */
export const CRASH_EXPERIMENTS = [
  { dir: "v1-crash", label: "v1, crash", version: "v1" },
  { dir: "v1-crash-isolated", label: "v1, crash (isolated accounts)", version: "v1" },
  { dir: "v2-final-crash", label: "v2, crash", version: "v2" },
  { dir: "v2-final-crash-isolated", label: "v2, crash (isolated accounts)", version: "v2" },
];

export function summarizeCrashRuns(experiment, rows) {
  const sum = (key) => rows.reduce((total, r) => total + (Number(r[key]) || 0), 0);
  return {
    ...experiment,
    runs: rows.length,
    kills: sum("kills_ledger") + sum("kills_notification"),
    payments: sum("payments"),
    violations: sum("violations_total"),
    runsWithViolations: rows.filter((r) => Number(r.violations_total) > 0).length,
  };
}

/** The best throughput per scenario in the Step 32 load test (bench.csv). */
export function summarizeBench(rows) {
  const best = new Map();
  for (const r of rows) {
    const row = { scenario: r.scenario, concurrency: Number(r.concurrency),
      throughputPerS: Number(r.throughput_per_s), p99Ms: Number(r.p99_ms) };
    const current = best.get(row.scenario);
    if (!current || row.throughputPerS > current.throughputPerS) best.set(row.scenario, row);
  }
  return [...best.values()];
}
