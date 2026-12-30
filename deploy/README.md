# Deploying to AWS (Step 33)

One EC2 instance runs the same Docker Compose stack as local dev, with
[`docker-compose.prod.yml`](docker-compose.prod.yml) on top. See
[D29](../docs/decisions.md) for why it's built this way.

```
 internet ──443/80──▶ Caddy (HTTPS, Let's Encrypt) ──▶ ledger-service ──▶ PostgreSQL
                         │                                  │
                         └─▶ Keycloak (token + keys only)   └─▶ Kafka ──▶ notification-service
```

- **Ports:** only 80 and 443 are open (security group), and only Caddy
  publishes a port. PostgreSQL, Kafka, Keycloak and both services are
  reachable only on the compose network. There's no SSH port: shell access
  goes through SSM Session Manager.
- **Keycloak through Caddy:** Caddy passes on only the token, key-set and
  discovery endpoints. The admin console, the master realm and the account
  pages return 404.
- **Secrets:** all of them are in one Secrets Manager secret, made locally by
  [`make-secret.sh`](make-secret.sh). At every boot,
  [`start.sh`](start.sh) reads it with the instance's IAM role, which may
  read that one secret and nothing else. It writes the values to
  `/run/ledger/env`, which is in memory and readable by root only. Keycloak
  fills its client secrets from them, so the `*-dev-secret` values in the
  repo don't work in production.
- **Reboots:** [`ledger.service`](ledger.service) (systemd) runs `start.sh`
  at every boot, and every container has `restart: unless-stopped`.
  PostgreSQL's data is on the encrypted EBS volume.
- **Real sending limits** (30 payments a minute, $10,000 a day, D26), and
  memory limits that fit 8 GB.

## Deploy

On your machine, with the [AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html)
installed and signed in (`aws configure` or `aws sso login`):

```bash
export AWS_REGION=us-east-1

# 1. The secret. Generated here and piped straight in, so it's never saved
#    to a file.
SECRET_ARN=$(aws secretsmanager create-secret --name ledger/prod \
  --secret-string "$(deploy/make-secret.sh)" --query ARN --output text)

# 2. The instance, security group, IAM role and Elastic IP (about 2 minutes).
aws cloudformation deploy --stack-name ledger \
  --template-file deploy/cloudformation.yaml \
  --capabilities CAPABILITY_IAM \
  --parameter-overrides SecretArn="$SECRET_ARN"

# 3. The URL.
URL=$(aws cloudformation describe-stacks --stack-name ledger \
  --query "Stacks[0].Outputs[?OutputKey=='PublicUrl'].OutputValue" --output text)
echo "$URL"
```

The first boot installs Docker, builds both images and gets the
certificate, which takes about 10 minutes. Then:

```bash
secret() { aws secretsmanager get-secret-value --secret-id ledger/prod \
  --query SecretString --output text | python3 -c "import sys,json;print(json.load(sys.stdin)['$1'])"; }

curl -s "$URL/actuator/health"
deploy/smoke-test.sh "$URL" "$(secret HARNESS_CLIENT_SECRET)" "$(secret MONITORING_CLIENT_SECRET)"
```

To check that it survives a reboot:

```bash
INSTANCE=$(aws cloudformation describe-stacks --stack-name ledger \
  --query "Stacks[0].Outputs[?OutputKey=='InstanceId'].OutputValue" --output text)
aws ec2 reboot-instances --instance-ids "$INSTANCE"
sleep 120
deploy/smoke-test.sh "$URL" "$(secret HARNESS_CLIENT_SECRET)" "$(secret MONITORING_CLIENT_SECRET)"
```

The accounts that the first smoke test opened should still be there, with
their balances.

## Operate

```bash
aws ssm start-session --target "$INSTANCE"     # a shell on the instance, no SSH
sudo journalctl -u ledger -b                   # what start.sh did on this boot
cd /opt/ledger && sudo docker compose -f docker-compose.yml -f deploy/docker-compose.prod.yml \
  --env-file /run/ledger/env --profile apps ps   # or: logs -f ledger-service
```

**Update to a newer commit:** `sudo git -C /opt/ledger pull && sudo systemctl restart ledger`.

**Tear down** (stops all charges except the secret's):

```bash
aws cloudformation delete-stack --stack-name ledger
aws secretsmanager delete-secret --secret-id ledger/prod --recovery-window-in-days 7
```

Deleting the secret means losing the encryption and audit keys. A new
deployment starts with a fresh database, so that only matters if you meant
to keep the data.

## Monthly cost

us-east-1, on-demand, running all month (730 hours), checked December 2026:

| Item | Price | Per month |
|---|---|---|
| EC2 t4g.large (2 vCPU, 8 GiB, Graviton) | $0.0672 / hour | $49.06 |
| EBS gp3, 30 GiB | $0.08 / GiB-month | $2.40 |
| Public IPv4 address (the Elastic IP) | $0.005 / hour | $3.65 |
| Secrets Manager, 1 secret | $0.40 / secret-month (+ $0.05 per 10,000 reads; one read per boot) | $0.40 |
| Data transfer out | the first 100 GB a month are free | $0.00 |
| **Total** | | **≈ $55.50** |

- **Stopping the instance** stops the $49.06 but not the volume or the
  address (about $6 a month).
- **Deleting the stack** stops everything except the secret.
- **Testing only:** an hour of testing costs about 8 cents.
- **A t4g.medium** (4 GiB, $24.53) would bring the total to about $31. It
  needs smaller memory limits than `docker-compose.prod.yml` sets, and it
  isn't tested.

**AWS Free plan accounts** (new accounts since mid-2025) allow only Free
Tier instance types, and t4g.large isn't one. Launch with
`InstanceType=m7i-flex.large` (x86_64, 2 vCPU, 8 GiB, $0.0958 an hour, about
$69.90 a month); the usage comes out of the plan's credits. That's how the
[recorded deployment](EVIDENCE.md) ran.

Prices are from the AWS pricing pages and third-party trackers, so check the
[AWS Pricing Calculator](https://calculator.aws/) before relying on them.

## What's checked, and where

| Check | Where |
|---|---|
| The template is valid (cfn-lint), and the scripts pass shellcheck | CI job `deploy — config checks` |
| In the production config, only Caddy publishes ports, every service restarts, Keycloak gets real secrets, the ledger uses the real limits and the public issuer | [`check-config.sh`](check-config.sh), in CI |
| Compose refuses to start if any one secret is missing | [`check-config.sh`](check-config.sh), in CI |
| The whole production config, run locally behind Caddy: the smoke test passes; the dev secret is rejected; the admin console is 404; no internal port is reachable; a crashed ledger restarts by itself; after a full stop, `start.sh` brings it back with the data intact | Step 33, by hand (see the commit message) |
| Running on EC2: reachable at the public URL, survives a reboot | `smoke-test.sh` against the real URL, before and after `reboot-instances`: [EVIDENCE.md](EVIDENCE.md) (one real deployment, 30 Dec 2026) |

## Known limitations

- **One instance.** There's no failover: an instance or zone outage takes the
  API down until it's replaced. The crash harness shows that no data is lost
  across restarts, but that's not the same as staying up.
- **No backups yet.** PostgreSQL lives on the instance's EBS volume, which is
  deleted with the stack. Scheduled EBS snapshots (Data Lifecycle Manager),
  or RDS, would be the next step.
- **Keycloak runs in dev mode** (`start-dev`, with its own embedded
  database). That's acceptable here because the realm is imported from the
  repo on every fresh container and holds no user data. A real deployment
  would run `start` with PostgreSQL behind it.
- **Images are built on the instance** at first boot, rather than pulled from
  a registry (ECR), so the first boot is slow.
- **Secrets on disk:** the decrypted secrets are never written to disk by
  `start.sh`, but Docker keeps each container's environment in its config
  under `/var/lib/docker`. That's readable by root only, and the volume is
  encrypted.
- **sslip.io:** the default host name depends on a third-party DNS service.
  Use your own domain (`PublicHost=api.example.com`, with an A record
  pointing at the Elastic IP) for anything you rely on.
