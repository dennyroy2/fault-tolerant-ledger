// Step 34: formatting, kept pure so it can be tested.

const dollars = new Intl.NumberFormat("en-US", { style: "currency", currency: "USD" });
const whole = new Intl.NumberFormat("en-US");

/** 250000 cents → "$2,500.00". */
export function formatCents(cents: number): string {
  return dollars.format(cents / 100);
}

/** 1018859 → "1,018,859". */
export function formatCount(n: number): string {
  return whole.format(Math.round(n));
}

/** "insufficient_funds" → "Insufficient funds". */
export function formatReason(reason: string): string {
  const words = reason.replace(/_/g, " ");
  return words.charAt(0).toUpperCase() + words.slice(1);
}

/** How long ago, compactly: "4s ago", "3m ago", "2h ago", "5d ago". */
export function formatAgo(iso: string, now: number): string {
  const seconds = Math.max(0, Math.round((now - Date.parse(iso)) / 1000));
  if (seconds < 60) return `${seconds}s ago`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes}m ago`;
  const hours = Math.floor(minutes / 60);
  if (hours < 48) return `${hours}h ago`;
  return `${Math.floor(hours / 24)}d ago`;
}

/** Milliseconds with sensible precision: 0.42 → "0.4 ms", 12.5 → "12.5 ms", 250 → "250 ms". */
export function formatMs(ms: number | null): string {
  if (ms === null) return "–";
  return `${ms < 100 ? ms.toFixed(1) : Math.round(ms)} ms`;
}
