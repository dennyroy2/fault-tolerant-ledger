import { useEffect, useState } from "react";

import { getJson } from "./api";

export interface Polled<T> {
  data: T | null;
  error: string | null;
  updatedAt: number | null;
}

/**
 * Fetches `path` now and every `everyMs`. Keeps the last good data when a
 * fetch fails, so a restarting ledger shows stale numbers with a warning
 * rather than an empty page.
 */
export function usePoll<T>(path: string, everyMs: number): Polled<T> {
  const [state, setState] = useState<Polled<T>>({ data: null, error: null, updatedAt: null });

  useEffect(() => {
    let stopped = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const controller = new AbortController();
    const tick = async () => {
      try {
        const data = await getJson<T>(path, controller.signal);
        if (!stopped) setState({ data, error: null, updatedAt: Date.now() });
      } catch (e) {
        if (!stopped) setState((s) => ({ ...s, error: e instanceof Error ? e.message : String(e) }));
      }
      if (!stopped && everyMs > 0) timer = setTimeout(tick, everyMs);
    };
    tick();
    return () => {
      stopped = true;
      controller.abort();
      clearTimeout(timer);
    };
  }, [path, everyMs]);

  return state;
}
