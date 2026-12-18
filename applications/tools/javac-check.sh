#!/usr/bin/env bash
# Fast, parallel-safe compile check for one module of the applications reactor.
# Compiles all main (and optionally test) sources of the module into a private temp
# directory, so several agents can run it at the same time without sharing target/.
#
# Usage: tools/javac-check.sh <module-dir> [path-filter] [--tests]
#   module-dir   e.g. manager/manager-server
#   path-filter  only print diagnostics whose file path contains this text
#                (e.g. core/template) - errors in other agents' files are hidden
#   --tests      also compile src/test/java (needs test-scoped classpath)
set -uo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"
MOD="$HERE/$1"; FILTER="${2:-}"; TESTS="${3:-}"
[ "$FILTER" = "--tests" ] && { FILTER=""; TESTS="--tests"; }
export PATH="$HOME/.m2/wrapper/dists/apache-maven-3.9.16/56ba1f9f/bin:$PATH"
CACHE="$MOD/target/.javac-check"; mkdir -p "$CACHE"
CP_FILE="$CACHE/classpath.txt"
if [ ! -s "$CP_FILE" ] || [ "$MOD/pom.xml" -nt "$CP_FILE" ]; then
  TMP="$CP_FILE.$$"
  (cd "$MOD" && mvn -q -o dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile="$TMP" >/dev/null 2>&1) \
    || (cd "$MOD" && mvn -q dependency:build-classpath -Dmdep.includeScope=test -Dmdep.outputFile="$TMP" >/dev/null 2>&1)
  mv -f "$TMP" "$CP_FILE"
fi
OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
SRCS=$(find "$MOD/src/main/java" -name '*.java' 2>/dev/null)
[ "$TESTS" = "--tests" ] && SRCS="$SRCS $(find "$MOD/src/test/java" -name '*.java' 2>/dev/null)"
[ -z "${SRCS// /}" ] && { echo "no sources"; exit 0; }
LOG="$OUT/javac.log"
# App modules compile runtime-foundation from source, so they never wait for it to be installed.
SP=""
case "$1" in runtime-foundation*) ;; *) SP="-sourcepath $HERE/runtime-foundation/src/main/java" ;; esac
# shellcheck disable=SC2086
javac -nowarn -Xmaxerrs 2000 -proc:none -encoding UTF-8 --release 17 -parameters $SP \
  -cp "$(cat "$CP_FILE")" -d "$OUT/classes" $SRCS > "$LOG" 2>&1
RC=$?
if [ -n "$FILTER" ]; then
  # print each diagnostic block whose header line mentions the filter
  awk -v f="$FILTER" '/^\/.*\.java:[0-9]+: (error|warning)/{p=index($0,f)>0} p' "$LOG"
  echo "--- errors in filter: $(grep -E '^/.*\.java:[0-9]+: error' "$LOG" | grep -c -- "$FILTER") / total errors: $(grep -cE '^/.*\.java:[0-9]+: error' "$LOG")"
else
  cat "$LOG"
fi
[ $RC -eq 0 ] && echo "COMPILE OK" || echo "COMPILE FAILED (rc=$RC)"
exit $RC
