import { describe, expect, it } from "vitest";

import { formatAgo, formatCents, formatCount, formatMs, formatReason } from "./format";

describe("format", () => {
  it("cents as dollars", () => {
    expect(formatCents(250000)).toBe("$2,500.00");
    expect(formatCents(1)).toBe("$0.01");
    expect(formatCents(0)).toBe("$0.00");
  });

  it("counts with separators", () => {
    expect(formatCount(1018859)).toBe("1,018,859");
    expect(formatCount(12.0)).toBe("12");
  });

  it("reasons as words", () => {
    expect(formatReason("insufficient_funds")).toBe("Insufficient funds");
    expect(formatReason("velocity_limit")).toBe("Velocity limit");
  });

  it("time ago", () => {
    const now = Date.parse("2026-12-31T12:00:00Z");
    expect(formatAgo("2026-12-31T11:59:56Z", now)).toBe("4s ago");
    expect(formatAgo("2026-12-31T11:57:00Z", now)).toBe("3m ago");
    expect(formatAgo("2026-12-31T10:00:00Z", now)).toBe("2h ago");
    expect(formatAgo("2026-12-26T12:00:00Z", now)).toBe("5d ago");
    expect(formatAgo("2026-12-31T12:00:05Z", now)).toBe("0s ago");   // clock skew: never negative
  });

  it("milliseconds", () => {
    expect(formatMs(0.42)).toBe("0.4 ms");
    expect(formatMs(12.5)).toBe("12.5 ms");
    expect(formatMs(250.4)).toBe("250 ms");
    expect(formatMs(null)).toBe("–");
  });
});
