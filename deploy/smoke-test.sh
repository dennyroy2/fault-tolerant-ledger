#!/usr/bin/env bash
# Step 33: checks a deployed ledger from the outside.
#
#   deploy/smoke-test.sh https://3-91-12-7.sslip.io <harness-client-secret> [<monitoring-client-secret>]
#
# Uses the "harness" client (accounts and payments) and, if given, the
# "monitoring" client. Exits non-zero on the first failed check.
set -euo pipefail
url=${1:?base url}; secret=${2:?harness client secret}; monitoring=${3:-}
fail() { echo "FAIL: $*" >&2; exit 1; }
ok() { echo "ok:   $*"; }
code() { curl -s -o /dev/null -w '%{http_code}' "$@"; }

token() {
  curl -sf -d grant_type=client_credentials -d client_id="$1" -d client_secret="$2" \
    "$url/realms/ledger/protocol/openid-connect/token" \
    | python3 -c 'import sys,json;print(json.load(sys.stdin)["access_token"])'
}

[ "$(code "$url/actuator/health")" = 200 ] || fail "health"
health=$(curl -s "$url/actuator/health")
echo "$health" | python3 -c 'import sys,json;h=json.load(sys.stdin);sys.exit(h["status"]!="UP" or "components" in h)' \
  || fail "health is not UP, or shows component details: $health"
ok "GET /actuator/health is 200 and shows no component details"
[ "$(code "$url/payments" -X POST)" = 401 ] || fail "no token should be 401"
ok "POST /payments without a token is 401"
[ "$(code -d grant_type=client_credentials -d client_id=harness -d client_secret=harness-dev-secret \
      "$url/realms/ledger/protocol/openid-connect/token")" = 401 ] || fail "dev secret accepted"
ok "the committed dev secret is rejected"
for path in /admin/ /admin/master/console/ /realms/master/protocol/openid-connect/token /realms/ledger/account; do
  [ "$(code "$url$path")" = 404 ] || fail "$path should be 404"
done
ok "Keycloak admin console, master realm and account pages are 404"

tok=$(token harness "$secret") || fail "token for harness"
ok "got a token for harness"
H="Authorization: Bearer $tok"
api() { curl -sf -H "$H" -H 'Content-Type: application/json' "$@"; }
id() { python3 -c 'import sys,json;print(json.load(sys.stdin)["id"])'; }
a=$(api -d '{"openingBalance":10000}' "$url/accounts" | id) || fail "create account"
b=$(api -d '{"openingBalance":0}' "$url/accounts" | id) || fail "create account"
ok "opened accounts $a and $b"
api -d "{\"requestId\":\"smoke-$(date +%s)-$RANDOM\",\"fromAccountId\":$a,\"toAccountId\":$b,\"amount\":2500}" \
  "$url/payments" > /dev/null || fail "payment"
bal=$(api "$url/accounts/$b" | python3 -c 'import sys,json;print(json.load(sys.stdin)["balance"])')
[ "$bal" = 2500 ] || fail "balance is $bal, not 2500"
ok "paid 2500 cents; account $b balance is 2500"

if [ -n "$monitoring" ]; then
  mtok=$(token monitoring "$monitoring") || fail "token for monitoring"
  # Read it whole first: "curl | grep -q" can fail under pipefail when grep
  # stops reading early.
  metrics=$(curl -sf -H "Authorization: Bearer $mtok" "$url/actuator/prometheus") || fail "metrics"
  grep -q '^ledger_payments_total' <<< "$metrics" || fail "no ledger metrics"
  ok "metrics readable with the monitoring client"
fi
echo "all checks passed: $url"
