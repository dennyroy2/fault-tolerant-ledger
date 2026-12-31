# Dashboard (Step 34)

A read-only operator view of the ledger. See the [README section](../README.md#dashboard)
and [D30](../docs/decisions.md).

```
browser ──▶ server/server.mjs ──(token for "dashboard", GET only)──▶ ledger-service
              │        └──(client credentials)──▶ Keycloak
              └── harness/results (read-only)
```

## Run it

With the stack up (`docker compose --profile apps up -d`):

```bash
docker compose --profile dashboard up -d     # http://localhost:3000
```

Or without Docker, with hot reload:

```bash
cd dashboard
npm install
npm run build
DASHBOARD_CLIENT_SECRET=dashboard-dev-secret npm run server   # :3000, the API
npm run dev                                                   # :5173, the page
```

## Tests

```bash
npm test          # Vitest (formatting) + node --test (allowlist, parsers)
npm run build     # type-check and build
```

## What the server allows

| Dashboard path | Ledger call |
|---|---|
| `GET /api/payments/recent?limit=N` (1–100) | `GET /payments/recent?limit=N` |
| `GET /api/reconciliation/latest` | `GET /reconciliation/runs/latest` |
| `GET /api/metrics` | `GET /actuator/prometheus`, summarized |
| `GET /api/harness` | none: reads `harness/results/*/runs.csv` |

Every other `/api` path is 404, and every method but `GET`/`HEAD` is 405.
