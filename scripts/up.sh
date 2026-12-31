#!/usr/bin/env bash
# Step 35: the whole stack in one command.
#
#   scripts/up.sh               start everything, then print what to try
#   scripts/up.sh --crash-run   ... and then run one crash run (needs Python 3.12+)
#   scripts/up.sh --down        stop everything (the database volume is kept)
#
# Creates .env with fresh encryption and audit keys the first time (never
# overwrites them: new keys can't read old account numbers or verify the old
# audit chain). Needs Docker with Compose v2.
set -euo pipefail
cd "$(dirname "$0")/.."

compose() { docker compose --profile apps --profile dashboard "$@"; }

if [ "${1:-}" = "--down" ]; then
  compose down
  exit 0
fi

# 1. Keys, once.
touch .env
for key in LEDGER_ENCRYPTION_KEY LEDGER_AUDIT_KEY; do
  if ! grep -q "^$key=" .env; then
    echo "$key=$(openssl rand -base64 32)" >> .env
    echo "created $key in .env (gitignored; keep it)"
  fi
done

# 2. PostgreSQL, Kafka, Keycloak, both services and the dashboard.
compose up -d --build

# 3. Wait for the ledger (the first build downloads dependencies: a few minutes).
printf "waiting for the ledger"
for _ in $(seq 1 120); do
  if curl -sf localhost:8080/actuator/health > /dev/null; then
    echo " up"
    break
  fi
  printf "."
  sleep 3
done
curl -sf localhost:8080/actuator/health > /dev/null || { echo; echo "the ledger didn't come up: docker compose logs ledger-service" >&2; exit 1; }

cat <<'EOF'

  API          http://localhost:8080      (OAuth2: tokens from Keycloak)
  Keycloak     http://localhost:8180      (realm "ledger"; dev-only client secrets)
  Dashboard    http://localhost:3000

  Try a payment:
    TOKEN=$(curl -s -d grant_type=client_credentials -d client_id=harness -d client_secret=harness-dev-secret \
      localhost:8180/realms/ledger/protocol/openid-connect/token | jq -r .access_token)
    curl -s -X POST localhost:8080/accounts -H "Authorization: Bearer $TOKEN" \
      -H 'Content-Type: application/json' -d '{"openingBalance":10000}'

  Watch it survive crashes:   scripts/up.sh --crash-run
  Stop:                       scripts/up.sh --down
EOF

# 4. Optionally: one crash run (load + random SIGKILLs + the seven invariants).
if [ "${1:-}" = "--crash-run" ]; then
  cd harness
  if [ ! -x .venv/bin/python ]; then
    python3 -m venv .venv
    .venv/bin/pip install -q -r requirements.txt
  fi
  .venv/bin/python -m harness crash --seed "${SEED:-7}"
fi
