import { useEffect, useRef, useState } from "react";

import type {
  HarnessSummary, Metrics, RecentPayment, RecentPayments, Reconciliation, ReconciliationRun,
} from "./api";
import { formatAgo, formatCents, formatCount, formatMs, formatReason } from "./format";
import { usePoll } from "./usePoll";

/** Re-renders every second, so "4s ago" keeps counting between polls. */
function useNow(): number {
  const [now, setNow] = useState(Date.now());
  useEffect(() => {
    const id = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(id);
  }, []);
  return now;
}

export function App() {
  const now = useNow();
  const payments = usePoll<RecentPayments>("/api/payments/recent?limit=12", 2000);
  const metrics = usePoll<Metrics>("/api/metrics", 2000);
  const reconciliation = usePoll<Reconciliation>("/api/reconciliation/latest", 10000);
  const harness = usePoll<HarnessSummary>("/api/harness", 0);

  const error = payments.error ?? metrics.error ?? reconciliation.error;
  const lastUpdate = Math.max(payments.updatedAt ?? 0, metrics.updatedAt ?? 0);

  return (
    <div className="page">
      <header className="top">
        <div>
          <h1>Ledger</h1>
          <p className="subtitle">Read-only operator view · refreshes every 2 seconds</p>
        </div>
        <ReconciliationBadge run={reconciliation.data} />
      </header>

      {error && (
        <div className="banner" role="alert">
          <span aria-hidden="true">⚠</span> Can't reach the ledger ({error}).
          {lastUpdate > 0 && <> Showing data from {formatAgo(new Date(lastUpdate).toISOString(), now)}.</>}
        </div>
      )}

      <Kpis metrics={metrics.data} />

      <div className="grid">
        <section className="card payments" aria-labelledby="payments-title">
          <h2 id="payments-title">Recent payments</h2>
          <PaymentsTable payments={payments.data?.payments ?? null} now={now} />
        </section>

        <section className="card" aria-labelledby="rejections-title">
          <h2 id="rejections-title">Rejections by reason</h2>
          <p className="note">Since the ledger last started</p>
          <Rejections metrics={metrics.data} />
        </section>

        <section className="card" aria-labelledby="recon-title">
          <h2 id="recon-title">Reconciliation</h2>
          <p className="note">Every 15 minutes: balances, ledger lines, events and the audit chain</p>
          <ReconciliationDetail run={reconciliation.data} now={now} />
        </section>

        <section className="card harness" aria-labelledby="harness-title">
          <h2 id="harness-title">Crash harness results</h2>
          <p className="note">Committed results in <code>harness/results</code></p>
          <HarnessTable summary={harness.data} />
        </section>
      </div>
    </div>
  );
}

// ---- KPIs ----------------------------------------------------------------------

function Kpis({ metrics }: { metrics: Metrics | null }) {
  const rejectedShare = metrics && metrics.completed + metrics.rejected > 0
    ? (metrics.rejected / (metrics.completed + metrics.rejected)) * 100 : null;
  return (
    <section className="kpis" aria-label="Since the ledger last started">
      <Kpi label="Payments completed" value={metrics ? formatCount(metrics.completed) : "–"}
        detail={metrics ? `${formatCount(metrics.replayed)} retries answered from the stored result` : ""} />
      <Kpi label="Rejected" value={metrics ? formatCount(metrics.rejected) : "–"}
        detail={rejectedShare === null ? "" : `${rejectedShare.toFixed(1)}% of decided requests`} />
      <Kpi label="p99 latency" value={metrics?.p99Ms ? formatMs(metrics.p99Ms) : "–"}
        detail={metrics && !metrics.p99Ms ? "no payments in the last ~30 seconds" : "payment logic, last ~30 seconds"} />
      <Kpi label="Outbox backlog" value={metrics?.outboxBacklog == null ? "–" : formatCount(metrics.outboxBacklog)}
        detail={metrics?.outboxOldestSeconds && metrics.outboxOldestSeconds >= 0.1 ? `oldest waiting ${metrics.outboxOldestSeconds.toFixed(1)} s`
          : "events waiting for Kafka"} />
    </section>
  );
}

function Kpi({ label, value, detail }: { label: string; value: string; detail: string }) {
  return (
    <div className="kpi">
      <div className="kpi-label">{label}</div>
      <div className="kpi-value">{value}</div>
      <div className="kpi-detail">{detail}</div>
    </div>
  );
}

// ---- recent payments -------------------------------------------------------------

function PaymentsTable({ payments, now }: { payments: RecentPayment[] | null; now: number }) {
  // Highlight rows that weren't there on the previous poll (not on first load).
  const seen = useRef<Set<number> | null>(null);
  const fresh = new Set<number>();
  if (payments && seen.current) {
    for (const p of payments) if (!seen.current.has(p.id)) fresh.add(p.id);
  }
  useEffect(() => {
    if (payments) seen.current = new Set(payments.map((p) => p.id));
  }, [payments]);

  if (!payments) return <p className="empty">Loading…</p>;
  if (payments.length === 0) return <p className="empty">No payments yet.</p>;
  return (
    <table>
      <thead>
        <tr>
          <th scope="col">Payment</th>
          <th scope="col">From → to</th>
          <th scope="col" className="num">Amount</th>
          <th scope="col">Status</th>
          <th scope="col" className="num">When</th>
        </tr>
      </thead>
      <tbody>
        {payments.map((p) => (
          <tr key={p.id} className={fresh.has(p.id) ? "fresh" : undefined}>
            <td className="mono">#{p.id}</td>
            <td className="mono">{p.fromAccountId} → {p.toAccountId}</td>
            <td className="num">{formatCents(p.amount)}</td>
            <td><Status ok={p.status === "COMPLETED"} label={p.status.toLowerCase()} /></td>
            <td className="num muted">{formatAgo(p.createdAt, now)}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

// ---- rejections ------------------------------------------------------------------

function Rejections({ metrics }: { metrics: Metrics | null }) {
  if (!metrics) return <p className="empty">Loading…</p>;
  const max = Math.max(1, ...metrics.rejections.map((r) => r.count));
  const total = metrics.rejected;
  return (
    <ul className="bars">
      {metrics.rejections.map((r) => {
        const share = total > 0 ? Math.round((r.count / total) * 100) : 0;
        return (
          <li key={r.reason} className="bar-row"
            title={`${formatReason(r.reason)}: ${formatCount(r.count)}${total > 0 ? ` (${share}% of rejections)` : ""}`}>
            <span className="bar-label">{formatReason(r.reason)}</span>
            <span className="bar-track" aria-hidden="true">
              {r.count > 0 && <span className="bar-fill" style={{ width: `${(r.count / max) * 100}%` }} />}
            </span>
            <span className="bar-value">{formatCount(r.count)}</span>
          </li>
        );
      })}
    </ul>
  );
}

// ---- reconciliation ----------------------------------------------------------------

function isRun(r: Reconciliation | null): r is ReconciliationRun {
  return r !== null && !("none" in r);
}

function ReconciliationBadge({ run }: { run: Reconciliation | null }) {
  if (!isRun(run)) {
    return <span className="badge neutral">{run ? "No reconciliation yet" : "Checking…"}</span>;
  }
  return run.clean
    ? <span className="badge good"><span aria-hidden="true">✓</span> Books balance</span>
    : <span className="badge critical"><span aria-hidden="true">✕</span> {run.mismatchCount} mismatches</span>;
}

function ReconciliationDetail({ run, now }: { run: Reconciliation | null; now: number }) {
  if (!run) return <p className="empty">Loading…</p>;
  if (!isRun(run)) return <p className="empty">No run yet. The first scheduled run is 15 minutes after start-up.</p>;
  return (
    <>
      <div className="recon-head">
        <Status ok={run.clean} label={run.clean ? "clean" : `${run.mismatchCount} mismatches`} />
        <span className="muted">
          run #{run.runId} · {run.trigger.toLowerCase()} · {formatAgo(run.finishedAt, now)}
        </span>
      </div>
      <dl className="checked">
        <div><dt>Accounts</dt><dd>{formatCount(run.accountsChecked)}</dd></div>
        <div><dt>Payments</dt><dd>{formatCount(run.paymentsChecked)}</dd></div>
        <div><dt>Events</dt><dd>{formatCount(run.eventsChecked)}</dd></div>
        <div><dt>Audit log</dt><dd>{formatCount(run.auditEntriesChecked)}</dd></div>
      </dl>
      {run.mismatches.length > 0 && (
        <ul className="mismatches">
          {run.mismatches.slice(0, 5).map((m, i) => (
            <li key={i}><code>{m.check}</code> {m.subject}: {m.detail}</li>
          ))}
        </ul>
      )}
    </>
  );
}

// ---- harness -------------------------------------------------------------------------

function HarnessTable({ summary }: { summary: HarnessSummary | null }) {
  if (!summary) return <p className="empty">Loading…</p>;
  if (summary.crash.length === 0) return <p className="empty">No harness results found.</p>;
  const spread = summary.bench.find((b) => b.scenario === "spread");
  return (
    <>
      <table>
        <thead>
          <tr>
            <th scope="col">Experiment</th>
            <th scope="col" className="num">Runs</th>
            <th scope="col" className="num">Kills</th>
            <th scope="col" className="num">Payments</th>
            <th scope="col" className="num">Invariant violations</th>
          </tr>
        </thead>
        <tbody>
          {summary.crash.map((e) => (
            <tr key={e.dir}>
              <td>{e.label}</td>
              <td className="num">{formatCount(e.runs)}</td>
              <td className="num">{formatCount(e.kills)}</td>
              <td className="num">{formatCount(e.payments)}</td>
              <td className="num">
                <Status ok={e.violations === 0}
                  label={e.violations === 0 ? "0" : `${formatCount(e.violations)} in ${e.runsWithViolations} runs`} />
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {spread && (
        <p className="note bench">
          Load test (Step 32): peak {formatCount(spread.throughputPerS)} payments/s at {spread.concurrency} clients,
          p99 {formatMs(spread.p99Ms)}.
        </p>
      )}
    </>
  );
}

// ---- shared ----------------------------------------------------------------------------

/** A status is never color alone: an icon and a word go with it. */
function Status({ ok, label }: { ok: boolean; label: string }) {
  return (
    <span className={`status ${ok ? "good" : "critical"}`}>
      <span aria-hidden="true">{ok ? "✓" : "✕"}</span> {label}
    </span>
  );
}
