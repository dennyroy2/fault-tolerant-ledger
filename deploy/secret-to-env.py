#!/usr/bin/env python3
"""Step 33: the Secrets Manager JSON (stdin) -> a compose env file (stdout).

Checks that every secret the stack needs is there and looks right, so a
broken secret stops the boot with a clear message instead of starting a
service that fails later. Prints nothing secret on error, only names.
"""

import base64
import json
import re
import sys

REQUIRED_KEYS = ["LEDGER_ENCRYPTION_KEY", "LEDGER_AUDIT_KEY"]                 # base64 of 32 bytes
REQUIRED_TOKENS = ["POSTGRES_PASSWORD", "KC_ADMIN_PASSWORD", "PAYMENT_CLIENT_SECRET",
                   "DASHBOARD_CLIENT_SECRET", "HARNESS_CLIENT_SECRET", "AUDITOR_CLIENT_SECRET",
                   "MONITORING_CLIENT_SECRET"]
TOKEN = re.compile(r"[A-Za-z0-9_\-]{16,}")       # nothing an env file or a shell could misread


def convert(text: str) -> str:
    try:
        secret = json.loads(text)
    except json.JSONDecodeError:
        raise SystemExit("secret is not valid JSON")
    if not isinstance(secret, dict):
        raise SystemExit("secret must be a JSON object")
    problems = []
    for name in REQUIRED_KEYS:
        value = secret.get(name)
        try:
            ok = isinstance(value, str) and len(base64.b64decode(value, validate=True)) == 32
        except ValueError:
            ok = False
        if not ok:
            problems.append(f"{name} must be base64 of 32 bytes")
    for name in REQUIRED_TOKENS:
        value = secret.get(name)
        if not (isinstance(value, str) and TOKEN.fullmatch(value)):
            problems.append(f"{name} must be 16+ letters, digits, '-' or '_'")
    if problems:
        raise SystemExit("bad secret: " + "; ".join(problems))
    return "".join(f"{name}={secret[name]}\n" for name in REQUIRED_KEYS + REQUIRED_TOKENS)


if __name__ == "__main__":
    sys.stdout.write(convert(sys.stdin.read()))
