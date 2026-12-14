#!/bin/bash
# Runs the routing / symbols / pauses / call-volume tests on a normal JDK (no Android needed). From the project root:  bash tools/tests/run_tests.sh
set -e
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
SRC="$ROOT/app/src/main/java/com/wajeeh/swifttts"
OUT="$(mktemp -d)"
mkdir -p "$OUT/t/com/wajeeh/swifttts"
cp "$ROOT"/tools/tests/*.java "$OUT/t/com/wajeeh/swifttts/"
javac -encoding UTF-8 -d "$OUT/c" "$SRC/ScriptRouter.java" "$SRC/Lang.java" "$SRC/WordRules.java" "$SRC/UrduArabic.java" \
      "$SRC/DebugLog.java" "$SRC/UrduWords.java" "$SRC/UrduWordData.java" "$SRC/Symbols.java" "$SRC/TextChunker.java" "$SRC/Audio.java" \
      "$SRC/CallVolumeCore.java" "$OUT/t/com/wajeeh/swifttts/"*.java 2>&1 | grep -v "^Note" || true
J="java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp $OUT/c"
echo "== routing (Urdu / Arabic)";    $J com.wajeeh.swifttts.RouteTest
echo "== random texts";               $J com.wajeeh.swifttts.Fuzz
echo "== symbols, pieces, pauses";    $J com.wajeeh.swifttts.PipelineTest
echo "== call volume (simulated phone)"; $J com.wajeeh.swifttts.CallVolTest
echo "ALL TESTS PASSED"
