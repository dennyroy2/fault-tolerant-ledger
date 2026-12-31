// Step 34: what the dashboard server (server/server.mjs) returns.

export interface RecentPayment {
  id: number;
  fromAccountId: number;
  toAccountId: number;
  amount: number;   // cents
  status: string;
  createdAt: string;
}

export interface RecentPayments {
  limit: number;
  payments: RecentPayment[];
}

export interface Metrics {
  completed: number;
  replayed: number;
  rejected: number;
  failed: number;
  rejections: { reason: string; count: number }[];
  p99Ms: number | null;
  outboxBacklog: number | null;
  outboxOldestSeconds: number | null;
  reconciliationMismatches: number | null;
}

export interface Mismatch {
  check: string;
  subject: string;
  detail: string;
}

export interface ReconciliationRun {
  runId: number;
  trigger: string;
  startedAt: string;
  finishedAt: string;
  clean: boolean;
  accountsChecked: number;
  paymentsChecked: number;
  eventsChecked: number;
  auditEntriesChecked: number;
  mismatchCount: number;
  mismatchesByCheck: Record<string, number>;
  mismatches: Mismatch[];
}

export type Reconciliation = ReconciliationRun | { none: true };

export interface CrashExperiment {
  dir: string;
  label: string;
  version: "v1" | "v2";
  runs: number;
  kills: number;
  payments: number;
  violations: number;
  runsWithViolations: number;
}

export interface HarnessSummary {
  crash: CrashExperiment[];
  bench: { scenario: string; concurrency: number; throughputPerS: number; p99Ms: number }[];
}

export async function getJson<T>(path: string, signal?: AbortSignal): Promise<T> {
  const response = await fetch(path, { signal, headers: { accept: "application/json" } });
  if (!response.ok) {
    let reason = `${response.status}`;
    try {
      reason = (await response.json()).error ?? reason;
    } catch {
      /* not JSON */
    }
    throw new Error(reason);
  }
  return response.json() as Promise<T>;
}
