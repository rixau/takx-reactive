#!/usr/bin/env bash
# check-jdk-pin.sh (#360): the JDK this build runs on is the one javafx-host/jdk-version.txt pins (an exact Eclipse
# Temurin 17 build). The JavaFX host jar's bytes depend on the JDK that compiles and zips it, and a release skips the
# host when Maven Central already holds byte-identical jars at its version (#311), so every CI job that builds the host
# for checking or publishing installs that exact build (actions/setup-java with
# `java-version-file: javafx-host/jdk-version.txt`), and the publish build runs this check before it builds anything.
#
# javafx-host/jdk-version.txt has two lines, both for one Temurin build:
#   1. the version as setup-java matches it exactly: Adoptium's semver for the build (17.0.21+100000002 for
#      17.0.21.1+2; Adoptium's API lists it as version_data.semver). setup-java reads only this first token.
#   2. the java.runtime.version that build reports (17.0.21.1+2), which this script compares.
# They can't be derived from each other (17.0.20.1+1 is 17.0.20+101), so both are written down.
#
#   scripts/check-jdk-pin.sh [<java executable>]
# Without an argument it checks the java Gradle uses, as ./gradlew picks it: $JAVA_HOME/bin/java when JAVA_HOME is set,
# else java on PATH. Exit 0 when java.runtime.version equals line 2 and java.vendor is Eclipse Adoptium (Temurin);
# 1 when it doesn't; 2 when the pin file is missing or malformed, or java can't be run.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
PIN_FILE=$ROOT/javafx-host/jdk-version.txt
err() { echo "::error::check-jdk-pin: $*" >&2; }
[ -s "$PIN_FILE" ] || { err "no pin in javafx-host/jdk-version.txt"; exit 2; }
SEMVER=$(sed -n 1p "$PIN_FILE" | tr -d '[:space:]')
PIN=$(sed -n 2p "$PIN_FILE" | tr -d '[:space:]')
# Exact builds, never a range: `17` or `17.0` would let the runner image pick the patch again.
[[ $SEMVER =~ ^17\.[0-9]+\.[0-9]+\+[0-9]+$ ]] && [[ $PIN =~ ^17\.[0-9]+\.[0-9]+(\.[0-9]+)?\+[0-9]+$ ]] \
  && [ "$(sed -n '3,$p' "$PIN_FILE" | tr -d '[:space:]')" = "" ] \
  || { err "javafx-host/jdk-version.txt must be two lines, setup-java's exact Temurin 17 version (like 17.0.21+100000002) and the java.runtime.version it reports (like 17.0.21.1+2); it is: $(tr '\n' ' ' < "$PIN_FILE")"; exit 2; }
# The same release: the runtime version's feature.interim.update equals the semver's.
[ "${PIN%%+*}" = "${SEMVER%%+*}" ] || [[ ${PIN%%+*} == "${SEMVER%%+*}".* ]] \
  || { err "javafx-host/jdk-version.txt's two lines name different releases ($SEMVER, $PIN)"; exit 2; }

if [ $# -gt 0 ]; then JAVA=$1
elif [ -n "${JAVA_HOME:-}" ]; then JAVA=$JAVA_HOME/bin/java
else JAVA=java; fi
PROPS=$("$JAVA" -XshowSettings:properties -version 2>&1) || { err "couldn't run $JAVA"; exit 2; }
prop() { printf '%s\n' "$PROPS" | sed -n "s/^ *$1 = //p" | head -1 | tr -d '\r'; }
RUNTIME=$(prop 'java\.runtime\.version')
VENDOR=$(prop 'java\.vendor')
[ -n "$RUNTIME" ] || { err "$JAVA printed no java.runtime.version"; exit 2; }
if [ "$RUNTIME" != "$PIN" ] || [ "$VENDOR" != "Eclipse Adoptium" ]; then
  WHO=${VENDOR:-an unknown vendor}
  err "$JAVA is $WHO's JDK $RUNTIME, but the JavaFX host is built with Eclipse Adoptium (Temurin) $PIN (javafx-host/jdk-version.txt, setup-java version $SEMVER). Install that JDK (actions/setup-java with java-version-file: javafx-host/jdk-version.txt); changing the pin is a deliberate step that may need a host version bump (docs/releasing.md, \"When the JavaFX host needs a version bump\")."
  exit 1
fi
echo "check-jdk-pin: $JAVA is Temurin $RUNTIME, the pinned JDK (javafx-host/jdk-version.txt)"
