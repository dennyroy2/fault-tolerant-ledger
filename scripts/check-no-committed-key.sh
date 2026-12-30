#!/usr/bin/env bash
# Step 26: fail if an encryption key is committed (D22).
#
# Looks in every tracked file for LEDGER_*_KEY (encryption, audit) or
# ledger.*.key set to a literal value that looks like a base64 key,
# and for tracked .env files. Placeholders such as ${LEDGER_ENCRYPTION_KEY:-}
# and the empty value in .env.example are fine.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

status=0

# NAME=value, NAME: value, "NAME": "value", key: value, ... where value is
# 40+ base64 characters (a 32-byte key is 44).
pattern='(LEDGER_[A-Z_]*KEY|(encryption|audit)\.key|^[[:space:]]*key)["'"'"']?[[:space:]]*[:=][[:space:]]*["'"'"']?[A-Za-z0-9+/]{40,}={0,2}'
if git grep -nIE "$pattern" -- . ':!scripts/check-no-committed-key.sh'; then
  echo "::error::Something that looks like an encryption key is committed (lines above). Remove it and rotate the key."
  status=1
fi

if git ls-files | grep -E '(^|/)\.env(\..*)?$' | grep -v '\.env\.example$'; then
  echo "::error::A .env file is tracked by git (above). It's for local secrets; remove it with git rm --cached."
  status=1
fi

[ $status -eq 0 ] && echo "OK: no encryption key in the repo."
exit $status
