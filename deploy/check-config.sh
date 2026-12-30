#!/usr/bin/env bash
# Step 33: checks the production compose configuration without starting it.
# Run by CI on every push; runs locally too (needs docker compose, python3).
#
#   * with a full set of (throwaway) secrets, the merged config is valid and:
#     only Caddy publishes ports (80, 443); every service restarts by itself;
#     Keycloak gets real client secrets, not the committed dev ones; the
#     ledger runs with the real sending limits;
#   * with any one secret missing, compose refuses to start.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

deploy/make-secret.sh | python3 deploy/secret-to-env.py > "$tmp/env"
printf 'PUBLIC_URL=https://ledger.example\nSITE_ADDRESS=ledger.example\n' >> "$tmp/env"

compose() { docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --profile apps "$@"; }

compose --env-file "$tmp/env" config --format json > "$tmp/config.json"
python3 - "$tmp/config.json" <<'PY'
import json, sys
services = json.load(open(sys.argv[1]))["services"]
problems = []
for name, svc in services.items():
    ports = sorted(int(p["published"]) for p in svc.get("ports", []))
    if name == "caddy":
        if ports != [80, 443]:
            problems.append(f"caddy publishes {ports}, expected [80, 443]")
    elif ports:
        problems.append(f"{name} publishes {ports}; only caddy may")
    if svc.get("restart") != "unless-stopped":
        problems.append(f"{name} restart is {svc.get('restart')!r}")
    if not svc.get("mem_limit"):
        problems.append(f"{name} has no memory limit")
env = services["keycloak"]["environment"]
for var in ("PAYMENT_CLIENT_SECRET", "DASHBOARD_CLIENT_SECRET", "HARNESS_CLIENT_SECRET",
            "AUDITOR_CLIENT_SECRET", "MONITORING_CLIENT_SECRET"):
    if not env.get(var) or "dev-secret" in env[var]:
        problems.append(f"keycloak {var} is not a real secret")
ledger = services["ledger-service"]["environment"]
if ledger.get("LEDGER_LIMITS_PAYMENTS_PER_MINUTE") != "30" or ledger.get("LEDGER_LIMITS_DAILY_SEND_CENTS") != "1000000":
    problems.append("ledger is not using the real sending limits (D26)")
if ledger.get("MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS") != "never" or ledger.get("MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS") != "never":
    problems.append("the public health endpoint shows component details")
if ledger.get("SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI") != "https://ledger.example/realms/ledger":
    problems.append("ledger issuer is not the public URL")
if problems:
    sys.exit("production config: " + "; ".join(problems))
print(f"ok: {len(services)} services; only caddy publishes ports (80, 443); all restart; "
      "real client secrets and limits; health shows no details")
PY

# Each secret is required: drop one at a time, compose must refuse.
names=()          # (not mapfile: macOS still ships bash 3.2)
while IFS= read -r name; do names+=("$name"); done < <(cut -d= -f1 "$tmp/env")
for name in "${names[@]}"; do
  grep -v "^$name=" "$tmp/env" > "$tmp/missing"
  if compose --env-file "$tmp/missing" config > /dev/null 2>&1; then
    echo "FAIL: compose accepted a config without $name" >&2
    exit 1
  fi
done
echo "ok: compose refuses to start without any one of the ${#names[@]} settings"
