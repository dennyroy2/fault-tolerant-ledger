#!/usr/bin/env bash
# Step 33: prints a fresh set of production secrets as one JSON object, for
# AWS Secrets Manager. Pipe it straight in so it never lands on disk:
#
#   aws secretsmanager create-secret --name ledger/prod \
#     --secret-string "$(deploy/make-secret.sh)"
#
# Keep the secret: LEDGER_ENCRYPTION_KEY and LEDGER_AUDIT_KEY can't be
# changed later without losing the encrypted data and the audit chain
# (D22, D23).
set -euo pipefail
b64() { openssl rand -base64 32; }
hex() { openssl rand -hex 24; }
cat <<JSON
{
  "LEDGER_ENCRYPTION_KEY": "$(b64)",
  "LEDGER_AUDIT_KEY": "$(b64)",
  "POSTGRES_PASSWORD": "$(hex)",
  "KC_ADMIN_PASSWORD": "$(hex)",
  "PAYMENT_CLIENT_SECRET": "$(hex)",
  "DASHBOARD_CLIENT_SECRET": "$(hex)",
  "HARNESS_CLIENT_SECRET": "$(hex)",
  "AUDITOR_CLIENT_SECRET": "$(hex)",
  "MONITORING_CLIENT_SECRET": "$(hex)"
}
JSON
