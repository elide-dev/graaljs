#!/usr/bin/env bash
# Invoked by run.sh --svm-check with the exact Myna output and library from Cargo.
set -euo pipefail
cd "$(dirname "$0")/.."
source ./toolchain.sh
: "${JAVA_HOME:?Use a GraalVM JDK with Native Image}"
gen=$(realpath "$1")
libdir=$(realpath "$2")
sdk="$JAVA_HOME/lib/svm"
jspecify=$(cd ../.. && mx classpath JSPECIFY)
tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
classes="$tmp/classes"
mkdir -p "$classes"

# Myna ABI 2 uses SVM symbols at image build time. Keep the SDK jars off
# the application classpath and include Myna's generated image configuration.
javac -Werror -Xlint:unchecked,rawtypes -proc:none -d "$classes" \
    -cp "$jspecify:$sdk/svm-shared.jar:$sdk/svm-guest-staging.jar:$sdk/svm-guest.jar" \
    "$gen"/TsConfig{Exception,Snapshot,Writer,NativeSnapshot}.java \
    "$gen/TsNatives.java" "$gen/TsNativesDirectives.java" "$gen/OxcLayout.java" \
    java/com/oracle/truffle/js/typescript/OxcMemory.java svm/*.java
cp -R "$gen/META-INF" "$classes"

allocator=$(./bench/mimalloc.sh)
flags=(-O2 -march=haswell --gc=shenandoah -H:+UnlockExperimentalVMOptions -H:+VMContinuations)
if [[ -n $ELIDE_TOOLCHAIN_HOME ]]; then
    flags+=("-H:CCompilerPath=$ts_cc" "-H:NativeLinkerOption=--ld-path=$ts_bin/ld.lld"
            -H:NativeLinkerOption=-flto=thin "-H:NativeLinkerOption=-Wl,--fat-lto-objects")
fi
flags+=("-H:NativeLinkerOption=-L$libdir" -H:NativeLinkerOption=-lgraaljs_typescript
        "-H:NativeLinkerOption=$allocator" -H:-UnlockExperimentalVMOptions)
cd "$tmp"
native-image "${flags[@]}" -cp "$classes" -o "$tmp/oxc-smoke" com.oracle.truffle.js.typescript.OxcSmoke
# Preload only the test process. Its Oxc shared library must use the same allocator.
LD_PRELOAD="$allocator${LD_PRELOAD:+:$LD_PRELOAD}" LD_LIBRARY_PATH="$libdir${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}" "$tmp/oxc-smoke"
