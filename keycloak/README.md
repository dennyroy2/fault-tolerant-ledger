# Keycloak (Step 24)

`ledger-realm.json` is imported when the `keycloak` container starts
(`start-dev --import-realm`). It defines the `ledger` realm:

| Client | Scopes in its tokens | Used by |
|---|---|---|
| `payment-client` | `payments:write`, `accounts:read` | a service that makes payments |
| `dashboard` | `accounts:read`, `audit:read`, `metrics:read` | the read-only operator dashboard (Step 34). Its server only ever sends `GET`s, so `POST /reconciliation/runs` is never reachable from it |
| `harness` | `payments:write`, `accounts:read`, `accounts:write`, `audit:read`, `metrics:read` | the crash harness |
| `auditor` | `audit:read` | someone who may only verify the audit chain (Step 27) |
| `monitoring` | `metrics:read` | a metrics scraper such as Prometheus (Step 31) |

The client secrets in `ledger-realm.json` are placeholders like
`${HARNESS_CLIENT_SECRET:harness-dev-secret}`: Keycloak fills each from that
environment variable, and falls back to the `*-dev-secret` value when it's not
set. Locally nothing is set, so the dev secrets work; in production
(`deploy/`, Step 33) every one is set from AWS Secrets Manager, and the dev
secrets are rejected.

All five use the **client-credentials** flow only: no users, no browser
login. Every token carries the audience `ledger-service`, which the ledger
requires. Tokens live 5 minutes.

Every account belongs to the client that opened it, and only that client
can read it or send money from it (Step 25). Get a token and call the
ledger:

```bash
TOKEN=$(curl -s -d grant_type=client_credentials \
  -d client_id=payment-client -d client_secret=payment-client-dev-secret \
  http://localhost:8180/realms/ledger/protocol/openid-connect/token | jq -r .access_token)
curl -H "Authorization: Bearer $TOKEN" http://localhost:8080/accounts/1
```

**The secrets in this file are for local development only.** They're
committed so `docker compose up` works with no setup, and they protect
nothing but a ledger on your own machine. A real deployment would create
the clients with generated secrets (or private-key JWT client
authentication) and never put them in source control. The admin console
is at http://localhost:8180 (user `admin`, password `admin`, also dev-only).
