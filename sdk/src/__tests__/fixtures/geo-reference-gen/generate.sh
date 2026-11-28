#!/usr/bin/env bash
# Regenerates ../geo-reference.json, the reference values for src/geo (docs/decisions/28-coordinates-in-typescript.md).
#
# Needs: a JDK; the ATAK CIV SDK's main.jar (ATAK_JAR; the fixture was made with 5.5.1.13) and an Android platform android.jar (ANDROID_JAR) to run
# ATAK's own CoordinateFormatUtilities; a TAKX install (TAKX_HOME, default /opt/TAKX) for its native
# GeoCalculations; Python 3 with geographiclib, pyproj and mgrs (pip install geographiclib pyproj mgrs).
# None of these are needed to run the tests, only to regenerate the data.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
: "${ATAK_JAR:?path to ATAK CIV SDK main.jar}" "${ANDROID_JAR:?path to android.jar}"
TAKX_HOME=${TAKX_HOME:-/opt/TAKX}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/out" "$work/natives"

python3 "$here/points.py" "$work/out"

# ATAK: formatting and parsing. android.util.Log is stubbed (android.jar's throws).
atak_cp="$work/classes:$ATAK_JAR:$ANDROID_JAR"
mkdir -p "$work/classes"
javac -proc:none -d "$work/classes" "$here/stub/android/util/Log.java"
javac -proc:none -cp "$atak_cp" -d "$work/classes" "$here/AtakGen.java"
java -cp "$atak_cp" AtakGen "$work/out/points.txt" > "$work/out/atak.tsv"
python3 "$here/parse_cases.py" "$work/out"
java -cp "$atak_cp" AtakGen --parse "$work/out/parse.tsv" > "$work/out/parse_atak.txt"

# TAKX: native distance and bearing. Extract the natives and give them the sonames they link against.
for j in $(find "$TAKX_HOME" -name '*.jar'); do
  if unzip -l "$j" 2>/dev/null | grep -q 'libs/linux64/.*\.so'; then unzip -oq "$j" 'libs/linux64/*' -d "$work/natives" || true; fi
done
lib="$work/natives/libs/linux64"
for pair in libspatialite.so:libspatialite.so.7 libassimp.so:libassimp.so.4 liblas.so:liblas.so.3 \
  liblas_c.so:liblas_c.so.3 libcrypto.so:libcrypto.so.81.3 libssl.so:libssl.so.81.3 libtbb.so:libtbb.so.2; do
  ln -sf "${pair%%:*}" "$lib/${pair##*:}"
done
takx_cp="$work/classes:$(find "$TAKX_HOME" -name '*.jar' | tr '\n' ':')"
javac -proc:none -cp "$takx_cp" -d "$work/classes" "$here/TakxDist.java"
LD_LIBRARY_PATH="$lib" java -Djava.library.path="$lib" -cp "$takx_cp" TakxDist "$work/out/pairs.txt" > "$work/out/takx.txt"

python3 "$here/build.py" "$work/out"
cp "$work/geo-reference.json" "$here/../geo-reference.json"
echo "wrote $here/../geo-reference.json"
