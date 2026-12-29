#!/usr/bin/env bash
# Parallel-safe JUnit run for one module: compiles main + test sources into a private temp dir
# (foundation from source, like javac-check.sh) and runs the JUnit Platform console launcher.
# Several agents can run it at once; it never touches target/classes.
#
# Usage: tools/junit-run.sh <module-dir> [class-name-pattern]
#   class-name-pattern  regex passed to --include-classname (default: all *Test/*Tests/*IT classes)
#                       e.g. '.*sessionmanager.*Test'
set -uo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
MOD="$HERE/$1"; PATTERN="${2:-.*(Test|Tests|IT)$}"
# make sure the cached classpath exists (javac-check builds it); its own result does not matter here
"$HERE/tools/javac-check.sh" "$1" "__no_filter_output__" >/dev/null 2>&1
CP="$(cat "$MOD/target/.javac-check/classpath.txt")"
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
SP=""
case "$1" in runtime-foundation*) ;; *) SP="-sourcepath $HERE/runtime-foundation/src/main/java" ;; esac
SRCS="$(find "$MOD/src/main/java" "$MOD/src/test/java" -name '*.java' 2>/dev/null)"
# Other agents may be half-way through writing their own tests. Test files that do not compile are
# skipped (and reported) so they never block this run; errors in src/main still fail the run.
SKIPPED=""
for attempt in 1 2 3 4 5 6; do
  rm -rf "$OUT/classes"
  # shellcheck disable=SC2086
  if javac -nowarn -Xmaxerrs 5000 -proc:none -encoding UTF-8 --release 17 -parameters $SP -cp "$CP" \
      -d "$OUT/classes" $SRCS > "$OUT/javac.log" 2>&1; then
    break
  fi
  BAD="$(grep -oE '^/[^:]+\.java(:[0-9]+: error)' "$OUT/javac.log" | sed 's/:[0-9]*: error$//' | sort -u)"
  if echo "$BAD" | grep -q '/src/main/java/' || [ -z "$BAD" ] || [ "$attempt" = 6 ]; then
    cat "$OUT/javac.log"; echo "COMPILE FAILED (main code, or test files still broken after skipping)"; exit 2
  fi
  SKIPPED="$SKIPPED $BAD"
  SRCS="$(printf '%s\n' $SRCS | grep -vxF "$BAD")"
done
[ -n "$SKIPPED" ] && echo "NOTE: skipped test files that do not compile (other agents may still be editing them):" \
  && printf '  %s\n' $SKIPPED | sed "s#$MOD/##"
for r in "$MOD/src/main/resources" "$MOD/src/test/resources" "$HERE/runtime-foundation/src/main/resources"; do
  [ -d "$r" ] && cp -R "$r/." "$OUT/classes/" 2>/dev/null
done
LAUNCHER="$(ls "$HOME"/.m2/repository/org/junit/platform/junit-platform-console-standalone/*/junit-platform-console-standalone-*.jar | sort -V | tail -1)"
cd "$MOD" && java -jar "$LAUNCHER" execute --disable-banner --details=summary --details-theme=ascii \
  --class-path "$OUT/classes:$CP" --scan-class-path "$OUT/classes" --include-classname "$PATTERN" 2>&1 \
  | grep -vE '^\s*$' | tail -60
