#!/usr/bin/env bash
# check-jdk-pin.sh (#360): the JDK this build runs on is the one javafx-host/jdk-version.txt pins (an exact Eclipse
# Temurin 17 patch, e.g. 17.0.21+2). The JavaFX host jar's bytes depend on the JDK that compiles and zips it, and a
# release skips the host when Maven Central already holds byte-identical jars at its version (#311), so every CI job
# that builds the host for checking or publishing installs that exact patch (actions/setup-java with
# `java-version-file: javafx-host/jdk-version.txt`), and the publish build runs this check before it builds anything.
#
#   scripts/check-jdk-pin.sh [<java executable>]
# Without an argument it checks the java Gradle uses, as ./gradlew picks it: $JAVA_HOME/bin/java when JAVA_HOME is set,
# else java on PATH. Exit 0 when java.runtime.version equals the pin and java.vendor is Eclipse Adoptium (Temurin);
# 1 when it doesn't; 2 when the pin file is missing or malformed, or java can't be run.
set -euo pipefail
ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
PIN_FILE=$ROOT/javafx-host/jdk-version.txt
err() { echo "::error::check-jdk-pin: $*" >&2; }
[ -s "$PIN_FILE" ] || { err "no pin in javafx-host/jdk-version.txt"; exit 2; }
PIN=$(tr -d '[:space:]' < "$PIN_FILE")
# An exact patch and build, never a range: `17` or `17.0` would let the runner image pick the patch again.
[[ $PIN =~ ^17\.[0-9]+\.[0-9]+\+[0-9]+$ ]] \
  || { err "javafx-host/jdk-version.txt is '$PIN', not an exact Temurin 17 version like 17.0.21+2"; exit 2; }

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
  err "$JAVA is $WHO's JDK $RUNTIME, but the JavaFX host is built with Eclipse Adoptium (Temurin) $PIN (javafx-host/jdk-version.txt). Install that JDK (actions/setup-java with java-version-file: javafx-host/jdk-version.txt); changing the pin is a deliberate step that may need a host version bump (docs/releasing.md, \"When the JavaFX host needs a version bump\")."
  exit 1
fi
echo "check-jdk-pin: $JAVA is Temurin $RUNTIME, the pinned JDK (javafx-host/jdk-version.txt)"
