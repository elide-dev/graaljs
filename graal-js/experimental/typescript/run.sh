#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
source ./toolchain.sh
: "${MYNA_JAR:?Point MYNA_JAR at the Elide-pinned Myna 0.31.0 jar}"
: "${MX_ALT_OUTPUT_ROOT:?Use an isolated mx output root}"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$MX_ALT_OUTPUT_ROOT/ts-native}"
out="$MX_ALT_OUTPUT_ROOT/ts"
mkdir -p "$out"
profile=debug
flags=()
if [[ ${TS_RELEASE:-0} == 1 ]]; then
    profile=release
    flags+=(--release)
    if [[ -n ${ELIDE_TOOLCHAIN_HOME:-} ]]; then
        flags+=(--config .cargo/elide-lto.toml)
        echo "ThinLTO via $ts_cc and LLD $ts_lld" >&2
    else
        echo "No Elide toolchain found, using standalone Rust ThinLTO" >&2
    fi
fi
cargo build "${flags[@]}" --locked --message-format=json > "$out/build.json"
gen=$(python3 - "$out/build.json" <<'PY'
import json, sys
for line in open(sys.argv[1]):
    msg = json.loads(line)
    if msg["reason"] == "build-script-executed" and "graaljs-typescript" in msg["package_id"]:
        print(msg["out_dir"] + "/myna")
PY
)
if [[ ${1:-} == --svm-check ]]; then
    exec ./svm/check.sh "$gen" "$CARGO_TARGET_DIR/$ts_target/$profile"
fi
cp=$(cd ../.. && mx classpath GRAALJS TRUFFLE_RUNTIME)
jspecify=$(cd ../.. && mx classpath JSPECIFY)
main=Spike
vm_flags=()
host=()
sources=(java/com/oracle/truffle/js/typescript/*.java drivers/*.java)
if [[ $# == 0 ]]; then
    main=FrontendTest
    vm_flags+=(-ea)
    sources+=(test/*.java)
elif [[ $1 == --corpus ]]; then
    main=CorpusTest
    vm_flags+=(-ea -Xmx1g)
    sources+=(test/CorpusTest.java)
    shift
elif [[ $1 == --jit-check ]]; then
    main=RuntimeTest
    sources+=(test/RuntimeTest.java)
    allocator=$(./bench/mimalloc.sh)
    host=(env "LD_PRELOAD=$allocator")
    vm_flags+=(-ea -XX:+UseShenandoahGC -XX:+UseCompactObjectHeaders -Xmx512m "-Dts.allocator=$allocator")
    shift
fi
# Drop obsolete frontend classes when a source or generated binding disappears.
rm -rf -- "$out/com/oracle/truffle/js/typescript"
javac -Xlint:unchecked,rawtypes -Werror -d "$out" -cp "$cp:$jspecify" -processorpath "$MX_ALT_OUTPUT_ROOT/truffle/dists/truffle-dsl-processor.jar" "$gen"/TsConfig{Exception,Snapshot,Writer}.java "$gen/TsNativesFFM.java" "$gen/OxcLayout.java" "${sources[@]}"
run_typescript() {
    "${host[@]}" java "${vm_flags[@]}" --enable-native-access=ALL-UNNAMED -Djava.library.path="$CARGO_TARGET_DIR/$ts_target/$profile" -cp "$out:$cp" com.oracle.truffle.js.typescript."$main" "$@"
}
run_typescript "$@"
if [[ $main == FrontendTest && ${TS_CHECK_HINTS:-0} == 1 ]]; then
    echo "Repeating frontend suite with ts.type-hints=true"
    vm_flags+=(-Dpolyglot.engine.AllowExperimentalOptions=true -Dpolyglot.ts.type-hints=true)
    run_typescript
fi
