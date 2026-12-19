#!/usr/bin/env bash
# Scans the service jars for secrets with the repository's gitleaks rules (phase-13 §2.5, P13-6;
# F13-h). "No secrets in build artifacts": what ships is checked, not only what is committed.
#
#   scripts/ci/scan-jars.sh [jar...]        default: services/*/target/*.jar
#
# What is scanned: each jar's own classes and resources, and the paystream-* libraries nested in
# BOOT-INF/lib. Third-party libraries are not ours to scan (and their test fixtures would be noise).
# gitleaks skips binary files, so every .class becomes a text file of its printable strings first.
#
# Before the real jars, a self-check: a throwaway jar with a freshly minted operator token planted
# in a resource and in a compiled class. If the scan does not fail on it, the scanner is broken and
# this script fails: "no leaks found" must mean something.
#
# Needs: gitleaks (or GITLEAKS=/path), unzip, strings, and a JDK (javac, jar) for the self-check.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CONFIG="$ROOT/.gitleaks.toml"
GITLEAKS="${GITLEAKS:-gitleaks}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# explode JAR DIR: unpack our code from a jar, classes turned into their strings.
explode() {
  local jar=$1 dir=$2
  mkdir -p "$dir"
  unzip -q -o "$jar" -d "$dir"
  if [[ -d "$dir/BOOT-INF/lib" ]]; then
    local lib
    for lib in "$dir"/BOOT-INF/lib/paystream-*.jar; do
      [[ -e $lib ]] || continue
      local into="$dir/BOOT-INF/paystream-libs/$(basename "$lib" .jar)"
      mkdir -p "$into"
      unzip -q -o "$lib" -d "$into"
    done
    rm -rf "$dir/BOOT-INF/lib"
  fi
  # Each string twice: as found, and without its first character. A constant-pool string is
  # preceded by its length, which is sometimes a printable character glued to the secret
  # ("5pso_..."), and the rules' word boundaries would miss it.
  find "$dir" -name '*.class' -print0 | while IFS= read -r -d '' class; do
    strings -a -n 8 "$class" | tee "$class.strings.txt" | sed 's/^.//' >> "$class.strings.txt"
    rm "$class"
  done
}

scan() {
  "$GITLEAKS" dir "$1" --config "$CONFIG" --no-banner --redact --exit-code 1 --log-level warn --verbose
}

# ---- self-check: the scanner must catch a planted secret --------------------------------------
plant="$WORK/plant"
mkdir -p "$plant/src" "$plant/classes/BOOT-INF/classes"
token="$("$ROOT/scripts/ops/new-operator-token.sh" planted | sed -n 's/^token: //p')"
printf 'paystream:\n  ops:\n    leaked: %s\n' "$token" > "$plant/classes/BOOT-INF/classes/application.yml"
token2="$("$ROOT/scripts/ops/new-operator-token.sh" compiled | sed -n 's/^token: //p')"
printf 'public class Planted { static final String T = "%s"; }\n' "$token2" > "$plant/src/Planted.java"
javac -d "$plant/classes/BOOT-INF/classes" "$plant/src/Planted.java"
(cd "$plant/classes" && jar cf "$WORK/planted.jar" .)
for case in resource class; do
  explode "$WORK/planted.jar" "$WORK/self-check-$case"
  # Keep only the plant under test, so each one must be caught on its own.
  if [[ $case == resource ]]; then
    find "$WORK/self-check-$case" -name '*.strings.txt' -delete
  else
    rm "$WORK/self-check-$case/BOOT-INF/classes/application.yml"
  fi
  if scan "$WORK/self-check-$case" > "$WORK/self-check-$case.out" 2>&1; then
    echo "SELF-CHECK FAILED: a token planted in a $case was not found; the jar scan can't be trusted." >&2
    exit 2
  fi
done
echo "self-check: planted tokens in a resource and in a class are both caught"

# ---- the real jars ---------------------------------------------------------------------------
if (($# == 0)); then
  shopt -s nullglob
  set -- "$ROOT"/services/*/target/*.jar
fi
(($# > 0)) || { echo "no jars to scan (build first: ./mvnw -B -DskipTests package)" >&2; exit 2; }

failed=0
for jar in "$@"; do
  dir="$WORK/jars/$(basename "$jar" .jar)"
  explode "$jar" "$dir"
  if scan "$dir"; then
    echo "ok    $(basename "$jar") ($(find "$dir" -type f | wc -l | tr -d ' ') files)"
  else
    echo "LEAK  $(basename "$jar")" >&2
    failed=1
  fi
done
exit $failed
