#!/usr/bin/env bash
# Build the Native Image companion against the host SDK, without invoking Cargo or Myna.
set -euo pipefail
: "${JAVA_HOME:?Set JAVA_HOME to the GraalVM used to build the host}"
cp=${1:?Usage: bridge.sh FRONTEND_CLASSPATH OUTPUT_JAR}
out=${2:?Specify an output JAR}
here=$(cd "$(dirname "$0")" && pwd)
tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
sdk="$JAVA_HOME/lib/svm"
jspecify=${JSPECIFY_JAR:-$(cd "$here/../../.." && mx classpath JSPECIFY)}
"$JAVA_HOME/bin/javac" -proc:none -Xlint:unchecked,rawtypes -Werror -d "$tmp" \
    -cp "$cp:$jspecify:$sdk/svm-shared.jar:$sdk/svm-guest-staging.jar:$sdk/svm-guest.jar" \
    "$here"/generated/com/oracle/truffle/js/typescript/{TsNatives,TsNativesDirectives,TsConfigNativeSnapshot}.java \
    "$here/SvmOxcMemory.java" "$here/guest/OxcImage.java"
"$JAVA_HOME/bin/jar" --create --file "$out" -C "$tmp" com -C "$here/generated" META-INF
