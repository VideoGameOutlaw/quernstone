#!/bin/sh
# Compiles the engine and its tests. Usage: ./build.sh [test [filter...]|jar|clean]
set -eu
cd "$(dirname "$0")"
OUT="${QUERN_OUT:-out}"
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}"
CMD="${1:-build}"
[ $# -gt 0 ] && shift
if [ "$CMD" = clean ]; then rm -rf "$OUT"; exit 0; fi
mkdir -p "$OUT/classes"
find src test -name '*.java' > "$OUT/sources.txt"
"${JAVA_BIN}javac" -nowarn --release 21 -Xlint:-options -d "$OUT/classes" @"$OUT/sources.txt"
case "$CMD" in
  build) echo "built $OUT/classes" ;;
  test) exec "${JAVA_BIN}java" -Xmx2g -ea ${QUERN_OPTS:-} -cp "$OUT/classes" quernstone.test.Main "$@" ;;
  jar) "${JAVA_BIN}jar" --create --file "$OUT/quernstone.jar" --main-class quernstone.cli.Shell -C "$OUT/classes" quernstone ; echo "$OUT/quernstone.jar" ;;
  *) echo "unknown command $CMD" >&2; exit 2 ;;
esac
