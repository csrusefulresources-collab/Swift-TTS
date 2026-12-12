#!/bin/bash
# Runs the Urdu/Arabic routing tests on a normal JDK (no Android needed). From the project root:  bash tools/tests/run_tests.sh
set -e
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$ROOT/app/src/main/java/com/wajeeh/swifttts"
OUT="$(mktemp -d)"
mkdir -p "$OUT/t/com/wajeeh/swifttts"
cp "$ROOT/tools/tests/RouteTest.java" "$ROOT/tools/tests/Fuzz.java" "$OUT/t/com/wajeeh/swifttts/"
javac -encoding UTF-8 -d "$OUT/c" "$SRC/ScriptRouter.java" "$SRC/Lang.java" "$SRC/WordRules.java" "$SRC/UrduArabic.java" \
      "$SRC/DebugLog.java" "$SRC/UrduWords.java" "$SRC/UrduWordData.java" "$OUT/t/com/wajeeh/swifttts/"*.java 2>&1 | grep -v "^Note" || true
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$OUT/c" com.wajeeh.swifttts.RouteTest
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$OUT/c" com.wajeeh.swifttts.Fuzz
