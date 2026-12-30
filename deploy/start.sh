#!/usr/bin/env bash
# Step 33: brings the stack up on the EC2 instance. Run by ledger.service at
# every boot, so the API comes back after a reboot by itself.
#
# Reads /etc/ledger/deploy.env (written by the instance's user data):
#   LEDGER_SECRET_ID  Secrets Manager secret holding the JSON from make-secret.sh
#   AWS_REGION        its region
#   ELASTIC_IP        the instance's fixed public address
#   PUBLIC_HOST       optional DNS name; default <ip-with-dashes>.sslip.io
#
# Secrets go to /run/ledger/env: /run is in memory, so they're never written
# to the instance's disk by this script, and the file is readable by root
# only.
set -euo pipefail

# For a local dry run these can be changed (deploy/README.md); on the
# instance they keep their defaults.
REPO=${REPO:-/opt/ledger}
ENV_DIR=${ENV_DIR:-/run/ledger}
SCHEME=${SCHEME:-https}
: "${LEDGER_SECRET_ID:?}" "${AWS_REGION:?}" "${ELASTIC_IP:?}"

host=${PUBLIC_HOST:-${ELASTIC_IP//./-}.sslip.io}
env_file=$ENV_DIR/env
# Caddy gets a certificate for a bare host name; "http://host" means plain HTTP.
site=$host
[ "$SCHEME" = https ] || site="$SCHEME://$host"

umask 077
mkdir -p "$ENV_DIR"
aws secretsmanager get-secret-value --region "$AWS_REGION" --secret-id "$LEDGER_SECRET_ID" \
    --query SecretString --output text \
  | python3 "$REPO/deploy/secret-to-env.py" > "$env_file.tmp"
{
  echo "PUBLIC_URL=$SCHEME://$host"
  echo "SITE_ADDRESS=$site"
} >> "$env_file.tmp"
mv "$env_file.tmp" "$env_file"

cd "$REPO"
docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml --env-file "$env_file" \
  --profile apps up -d --build --remove-orphans

# Wait until the API answers through Caddy (HTTPS, so this also waits for
# the certificate). Not fatal: the containers keep starting either way.
for _ in $(seq 1 90); do
  if curl -sf "$SCHEME://$host/actuator/health" > /dev/null; then
    echo "ledger is up at $SCHEME://$host"
    exit 0
  fi
  sleep 5
done
echo "ledger not answering at $SCHEME://$host yet; see: docker compose logs" >&2
