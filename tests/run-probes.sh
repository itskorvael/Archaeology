#!/usr/bin/env bash
# Builds Archaeology plus its probe, starts a scratch Paper server twice (a restart in between) and prints one PASS or
# FAIL line per check. Exits 0 only if every check passed in both phases.
#
#   tests/run-probes.sh            run everything on Paper 26.1.2
#   tests/run-probes.sh -q         only show failures and the summary
#   KEEP=1 tests/run-probes.sh     keep the scratch server (and its logs) afterwards
#   MC=26.2 tests/run-probes.sh    run on Paper 26.2 instead
#
# It copies a Paper server folder (paper.jar, libraries/, cache/, eula.txt) and never touches the original, so nothing
# is downloaded and no real world is used. The scratch world is a new flat world.
#   PAPER_DIR=/path/to/server tests/run-probes.sh
# and needs a Java 25 runtime (JAVA25=/path/to/jdk-25/Contents/Home, or the one Gradle already downloaded).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
QUIET=0
[ "${1:-}" = "-q" ] && QUIET=1
MC="${MC:-26.1.2}"

case "$MC" in
  26.1.2) PAPER_API_VERSION="26.1.2.build.74-stable"; API="26.1" ;;
  26.2)   PAPER_API_VERSION="26.2.build.134-stable";  API="26.2" ;;
  *) echo "MC must be 26.1.2 or 26.2"; exit 2 ;;
esac

JAVA_HOME_25="${JAVA25:-}"
if [ -z "$JAVA_HOME_25" ]; then
  for candidate in "$HOME"/.gradle/jdks/*25*/*/Contents/Home "$HOME"/.gradle/jdks/*25*/Contents/Home /Library/Java/JavaVirtualMachines/*25*/Contents/Home; do
    if [ -x "$candidate/bin/java" ]; then JAVA_HOME_25="$candidate"; break; fi
  done
fi
[ -x "${JAVA_HOME_25:-}/bin/java" ] || { echo "No Java 25 found. Set JAVA25=/path/to/jdk-25 home."; exit 2; }

PAPER_DIR="${PAPER_DIR:-$ROOT/../ExileBounty/run/paper-$MC}"
[ -f "$PAPER_DIR/paper.jar" ] || { echo "No Paper server at $PAPER_DIR. Set PAPER_DIR to a Paper $MC folder."; exit 2; }

echo "Building Archaeology for $MC..."
( cd "$ROOT" && ./gradlew build probeJar -q -PmcVersion="$MC" -PpaperApi="$PAPER_API_VERSION" -PapiVersion="$API" 2>&1 | grep -v '^Note:' || true )
PROBE_JAR="$ROOT/build/libs/Archaeology-1.0.0-probe-mc$MC.jar"
[ -f "$PROBE_JAR" ] || { echo "Build failed: $PROBE_JAR is missing."; exit 2; }

WORK="$(mktemp -d "${TMPDIR:-/tmp}/archaeology-probe.XXXXXX")"
cleanup() {
  pkill -f "$WORK/paper.jar" 2>/dev/null || true
  if [ "${KEEP:-0}" = "1" ]; then echo "Kept $WORK"; else rm -rf "$WORK"; fi
}
trap cleanup EXIT

mkdir -p "$WORK/plugins"
cp "$PROBE_JAR" "$WORK/plugins/"
cp "$PAPER_DIR/paper.jar" "$PAPER_DIR/eula.txt" "$WORK/"
[ -d "$PAPER_DIR/libraries" ] && cp -R "$PAPER_DIR/libraries" "$WORK/"
[ -d "$PAPER_DIR/cache" ] && cp -R "$PAPER_DIR/cache" "$WORK/"
PORT=$((25700 + RANDOM % 200))
cat > "$WORK/server.properties" <<EOF
server-port=$PORT
online-mode=false
level-type=minecraft\:flat
generate-structures=false
spawn-protection=0
view-distance=4
simulation-distance=4
allow-nether=false
max-players=1
EOF

run_phase() {
  local phase="$1" log="$WORK/server-phase$1.log"
  echo "Running phase $phase on a scratch server (port $PORT)..."
  ( cd "$WORK" && perl -e 'alarm 600; exec @ARGV' "$JAVA_HOME_25/bin/java" -Xmx2G -Darchaeology.probe=1 \
      -Darchaeology.probe.phase="$phase" -jar paper.jar --nogui < /dev/null > "$log" 2>&1 ) || true
  local lines
  lines="$(grep -E '\[Archaeology\] (PASS|FAIL|INFO|==|RESULT)' "$log" | sed -E 's/^\[[0-9:]+ [A-Z]+\]: \[Archaeology\] //' || true)"
  if [ "$QUIET" = "1" ]; then
    echo "$lines" | grep -E '^(FAIL|RESULT)' || true
  else
    echo "$lines"
  fi
  grep -E 'Exception|ERROR|SEVERE' "$log" | grep -v 'Archaeology\] FAIL' | head -20 || true
  RESULT="$(echo "$lines" | grep '^RESULT' || true)"
  if [ -z "$RESULT" ]; then
    echo "Phase $phase never reported. Last server output:"
    tail -30 "$log"
    return 2
  fi
  echo "$RESULT" | grep -q 'fail=0' || return 1
  return 0
}

STATUS=0
run_phase 1 || STATUS=$?
if [ "$STATUS" != "2" ]; then
  run_phase 2 || STATUS=$?
fi

if [ "$STATUS" = "0" ]; then
  echo "All checks passed."
else
  echo "Some checks FAILED (or a phase did not report)."
fi
exit "$STATUS"
