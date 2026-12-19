#!/usr/bin/env bash
# Mints an operator token for the actuator ops endpoints (phase-13 §4, P13-1).
#
#   scripts/ops/new-operator-token.sh <name>
#
# Prints two lines:
#   token  - give this to the operator, once; store it in a password manager. Never commit it.
#   entry  - "<name>:<sha256>" for PAYSTREAM_OPERATORS (comma-separated) on the services.
# The services only ever hold the hash, so a leaked config file does not leak a token.
set -euo pipefail

name="${1:-}"
if [[ ! $name =~ ^[a-z][a-z0-9-]{1,31}$ ]]; then
  echo "usage: $0 <name>   (2-32 chars: a-z, 0-9, '-', starting with a letter)" >&2
  exit 2
fi

# 32 random bytes -> 43 base64url characters, no padding.
secret=$(head -c 32 /dev/urandom | base64 | tr '+/' '-_' | tr -d '=\n')
[[ ${#secret} == 43 ]] || { echo "unexpected secret length ${#secret}" >&2; exit 1; }
token="pso_${name}_${secret}"
hash=$(printf '%s' "$token" | sha256sum | cut -d' ' -f1)

echo "token: $token"
echo "entry: $name:$hash"
