#!/usr/bin/env bash
# Builds a CycloneDX SBOM for every deployable and checks them with OSV-Scanner
# (Phase 13 §2.7, F13-l). Needs the modules packaged first (`verify` or `package -DskipTests`).
#
# Fails on any known vulnerability not listed in osv-scanner.toml, and on a toml entry without a
# reason or an expiry. Before the real scan it scans a fixture SBOM with a package that has known
# vulnerabilities (log4j-core 2.14.1): if that comes back clean, the scanner or its database isn't
# working, and "no issues found" would mean nothing.
#
# Env: OSV_SCANNER (binary, default osv-scanner on PATH); OSV_OFFLINE=1 to use a downloaded
# database instead of api.osv.dev (for machines that can't reach it).
set -euo pipefail
cd "$(dirname "$0")/../.."

osv="${OSV_SCANNER:-osv-scanner}"
config=osv-scanner.toml
modules=$(sed -n 's#^ *<module>\(\(services\|simulators\)/[^<]*\)</module>#\1#p' pom.xml | paste -sd, -)
mode=()
if [[ "${OSV_OFFLINE:-0}" == 1 ]]; then
  mode=(--offline-vulnerabilities --download-offline-databases)
fi

# 1. Every ignore carries a reason and an expiry.
entries=$(grep -c '^\[\[IgnoredVulns\]\]' "$config" || true)
reasons=$(grep -cE '^reason *= *"[^"]{20,}"' "$config" || true)
expiries=$(grep -cE '^ignoreUntil *= *[0-9]{4}-[0-9]{2}-[0-9]{2}' "$config" || true)
if [[ "$entries" != "$reasons" || "$entries" != "$expiries" ]]; then
  echo "osv-scan: $config has $entries ignore(s), $reasons reason(s) of 20+ chars, $expiries expiry date(s): each ignore needs both" >&2
  exit 2
fi

# 2. The scanner finds what it should.
set +e
"$osv" scan source "${mode[@]}" --config "$config" -L scripts/ci/fixtures/known-vulnerable.cdx.json \
  --format json > /tmp/osv-self-check.json 2>/dev/null
rc=$?
set -e
if [[ $rc -ne 1 ]] || ! grep -q 'log4j-core' /tmp/osv-self-check.json; then
  echo "osv-scan: self-check failed (exit $rc): the planted log4j-core 2.14.1 was not reported" >&2
  exit 2
fi
echo "osv-scan: self-check ok (planted vulnerable package reported)"

# 3. The real SBOMs: runtime dependencies of what ships.
./mvnw -B -ntp -q cyclonedx:makeBom -pl "$modules" -am  # -am: the libs come from this build, not ~/.m2
args=()
for m in ${modules//,/ }; do
  args+=(-L "$m/target/bom.json")
done
echo "osv-scan: scanning $(( ${#args[@]} / 2 )) SBOMs, one per deployable"
"$osv" scan source "${mode[@]}" --config "$config" "${args[@]}" --format table
