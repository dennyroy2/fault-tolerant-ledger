# Step 33 evidence: one real deployment on AWS

The stack in [`cloudformation.yaml`](cloudformation.yaml) was launched once
on 30 December 2026, checked from outside, rebooted, checked again, and then
deleted. It isn't kept running, because it would cost about $55–70 a month
(see [the runbook](README.md#monthly-cost)). The same commands bring it back
in about 6 minutes.

| | |
|---|---|
| Date | 2026-12-30, 22:55–23:07 UTC (12 minutes) |
| Region | us-east-1 |
| Instance | `m7i-flex.large` (x86_64, 2 vCPU, 8 GiB), Amazon Linux 2023 |
| URL | `https://18-235-36-61.sslip.io` (**torn down**. AWS has since given the IP to another customer, so this name now reaches someone else's server. Don't enter anything there.) |
| Commit deployed | `1e1c106`, then updated in place to `5e96dd0` |
| Cost | about $0.02 of EC2 time (12 minutes at $0.0958 an hour), paid from the account's Free plan credits |

## Timeline (UTC)

| Time | What happened |
|---|---|
| 22:48 | First launch with the default `t4g.large`. Refused: the account is on AWS's Free plan, which allows only Free Tier instance types, and t4g.large isn't one. The stack rolled back with nothing created. |
| 22:55 | The template now picks the AMI and Docker plugins by CPU type (`5e96dd0`). Relaunched with `InstanceType=m7i-flex.large`. |
| 22:58 | CloudFormation finished: security group, IAM role, Elastic IP, instance. |
| 23:01:23 | `/actuator/health` answered 200 over HTTPS. **First boot took 6 minutes** from the `deploy` command (Docker install, two image builds, Let's Encrypt certificate). |
| 23:01:35 | Smoke test 1 passed. |
| 23:02 | Found: the public health endpoint listed the database type and disk space. Fixed in `docker-compose.prod.yml` (`5e96dd0`) and pushed. |
| 23:03 | Updated in place through SSM Run Command (`git pull`, `systemctl restart ledger`, the runbook's update path). Account 2 still had its 2,500 cents. |
| 23:04:03 | Smoke test 2 passed, including the new "no component details" check. |
| 23:04:12 | `aws ec2 reboot-instances`. |
| 23:04:31 | The instance was booted again (`uptime -s`). |
| 23:05:07 | The API answered again, **55 seconds after the reboot command**. |
| 23:05:19 | Smoke test 3 passed; all earlier balances were intact. |
| 23:05:37 | Audit chain intact; reconciliation clean. |
| 23:06:30 | `aws cloudformation delete-stack`. |
| 23:07:38 | Stack deleted: instance terminated, Elastic IP released, the URL no longer answers. |
| 23:19 | The secret `ledger/prod` deleted. Nothing from this deployment is left in the account. |

## Smoke tests

Before the fix (23:01:35):

```
ok:   GET /actuator/health is 200
ok:   POST /payments without a token is 401
ok:   the committed dev secret is rejected
ok:   Keycloak admin console, master realm and account pages are 404
ok:   got a token for harness
ok:   opened accounts 1 and 2
ok:   paid 2500 cents; account 2 balance is 2500
ok:   metrics readable with the monitoring client
all checks passed: https://18-235-36-61.sslip.io
```

After the update, before the reboot (23:04:03):

```
ok:   GET /actuator/health is 200 and shows no component details
ok:   POST /payments without a token is 401
ok:   the committed dev secret is rejected
ok:   Keycloak admin console, master realm and account pages are 404
ok:   got a token for harness
ok:   opened accounts 3 and 4
ok:   paid 2500 cents; account 4 balance is 2500
ok:   metrics readable with the monitoring client
all checks passed: https://18-235-36-61.sslip.io
```

After the reboot (23:05:19):

```
ok:   GET /actuator/health is 200 and shows no component details
ok:   POST /payments without a token is 401
ok:   the committed dev secret is rejected
ok:   Keycloak admin console, master realm and account pages are 404
ok:   got a token for harness
ok:   opened accounts 5 and 6
ok:   paid 2500 cents; account 6 balance is 2500
ok:   metrics readable with the monitoring client
all checks passed: https://18-235-36-61.sslip.io
```

## The data survived the reboot

Balances read after the reboot, before smoke test 3. Accounts 1 and 3 each
opened with 10,000 cents and sent 2,500; accounts 2 and 4 each received
those 2,500:

```
account 1 balance 7500
account 2 balance 2500
account 3 balance 7500
account 4 balance 2500
```

On the instance after the reboot (through SSM, no SSH):

```
ledger.service: active
start.sh: "ledger is up at https://18-235-36-61.sslip.io"   (23:05:14)
caddy                 Up 46 seconds
kafka                 Up 46 seconds (healthy)
keycloak              Up 47 seconds (healthy)
ledger-service        Up 46 seconds
notification-service  Up 46 seconds
postgres              Up 46 seconds (healthy)
memory: 1.7 GiB used of 7.6 GiB
/run/ledger/env: -rw------- (root only)
```

Audit and reconciliation, with the `auditor` client (23:05:37):

```
audit: intact, 9 entries checked, 0 breaks
reconciliation: clean, 6 accounts, 3 payments, 3 events, 9 audit entries, 0 mismatches
```

## From outside

```
http://…/actuator/health   308 Permanent Redirect → https://…
certificate                CN=18-235-36-61.sslip.io, issued by Let's Encrypt (YE1), valid to 2027-03-30
TLS                        TLSv1.3, HTTP/2
ports                      80 open, 443 open
                           22, 2375, 2376, 5432, 8080, 8081, 8180, 9092, 9093 closed
```

## What this checked that local runs couldn't

- The user data on a real Amazon Linux 2023 instance: Docker, the Compose and
  Buildx plugin downloads, the clone, the systemd unit.
- The instance role reading the secret through IMDSv2, with the real `aws`
  CLI. Locally that was a stand-in.
- A real Let's Encrypt certificate through Caddy.
- The security group, seen from the internet.
- A real reboot (systemd at boot, then the restart policies), not a
  simulated stop and start.
- The runbook's in-place update.

## What it found

1. **The default instance type is refused on Free plan accounts.** The
   template now also takes `m7i-flex.large` and `t3.large` (x86_64), and
   chooses the AMI and plugin downloads to match.
2. **The public health endpoint showed component details**: the database
   type, the disk size and free space. Production now answers only the status
   (and the names of the two probe groups). `check-config.sh` (in CI) and
   `smoke-test.sh` both check this now.
3. A `HEAD` request to `/actuator/health` gets 401, because the security
   rule allows only `GET`. Docker, the harness and `start.sh` all use `GET`,
   so this was left as it is.
