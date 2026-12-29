#!/usr/bin/env bash
# Build the opt-in Native Image with the entire guest, Truffle JIT and Myna C bindings.
# TS_IMAGE_OPT=2 (default) builds the benchmark image. Use TS_IMAGE_OPT=b for quick checks.
# No arguments runs the Tier 2 tests. File arguments evaluate trusted .ts, .mts or .mjs modules.
set -euo pipefail
caller=$PWD
cd "$(dirname "$0")/.."
source ./toolchain.sh
: "${JAVA_HOME:?Use the Elide GraalVM with Shenandoah and continuations}"
: "${MX_ALT_OUTPUT_ROOT:?Use the mx output root containing GRAALJS and TRUFFLE_RUNTIME}"
: "${MYNA_JAR:?Point MYNA_JAR at the Elide-pinned Myna jar}"
: "${ELIDE_TOOLCHAIN_HOME:?The Elide toolchain is required}"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$MX_ALT_OUTPUT_ROOT/ts-native}"
opt=${TS_IMAGE_OPT:-2}
case "$opt" in
    2) image=oxc-myna-O2 ;;
    b) image=oxc-myna-quick ;;
    *) echo 'Expected TS_IMAGE_OPT=2 or TS_IMAGE_OPT=b' >&2; exit 1 ;;
esac
out="$MX_ALT_OUTPUT_ROOT/ts-guest"
mkdir -p "$out"
out=$(realpath "$out")
tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
cp=$(cd ../.. && mx classpath GRAALJS TRUFFLE_RUNTIME)
allocator=$(./bench/mimalloc.sh)
cargo build --quiet --release --config .cargo/elide-lto.toml --locked --message-format=json > "$tmp/build.json"
gen=$(python3 - "$tmp/build.json" <<'PY'
import json, sys
for line in open(sys.argv[1]):
    msg = json.loads(line)
    if msg["reason"] == "build-script-executed" and "graaljs-typescript" in msg["package_id"]:
        print(msg["out_dir"] + "/myna")
PY
)
libdir=$(realpath "$CARGO_TARGET_DIR/$ts_target/release")
classes="$tmp/classes"
mkdir -p "$classes"
sdk="$JAVA_HOME/lib/svm"
javac -Xlint:unchecked,rawtypes -Werror -d "$classes" -cp "$cp:$sdk/svm-shared.jar:$sdk/svm-guest-staging.jar:$sdk/svm-guest.jar" \
    -processorpath "$MX_ALT_OUTPUT_ROOT/truffle/dists/truffle-dsl-processor.jar" \
    "$gen/TsNatives.java" "$gen/TsNativesDirectives.java" "$gen/TsNativesFFM.java" "$gen/OxcLayout.java" \
    java/*.java svm/SvmOxcMemory.java svm/guest/*.java
cp -R "$gen/META-INF" "$classes"

pkg=com.oracle.truffle.js.typescript
cd "$tmp"
native-image "-O$opt" -march=haswell -J-Xmx16g --parallelism=12 --gc=shenandoah \
    -H:+UnlockExperimentalVMOptions -H:+VMContinuations -H:+VMContinuationsWithRuntimeCompilation \
    -H:+LazyDeoptimization -H:MaxRuntimeCompileMethods=17000 \
    "-H:CCompilerPath=$ts_cc" "-H:NativeLinkerOption=--ld-path=$ts_bin/ld.lld" \
    "-H:NativeLinkerOption=-L$libdir" -H:NativeLinkerOption=-lgraaljs_typescript -H:-UnlockExperimentalVMOptions \
    --enable-native-access=ALL-UNNAMED -J--enable-native-access=ALL-UNNAMED \
    "--features=$pkg.OxcImage\$Register" "--initialize-at-run-time=$pkg.TypeScript\$Native" \
    -cp "$classes:$cp" -o "$tmp/$image.bin" "$pkg.guest.OxcGuest" > "$out/$image.log" 2>&1 || {
        tail -80 "$out/$image.log" >&2
        exit 1
    }
mv "$tmp/$image.bin" "$out/"
# Environment variables must expand when running the generated launcher.
# shellcheck disable=SC2016
{
    printf '#!/usr/bin/env bash\nset -euo pipefail\n'
    printf 'export LD_PRELOAD=%q${LD_PRELOAD:+:$LD_PRELOAD}\n' "$allocator"
    printf 'export LD_LIBRARY_PATH=%q${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\n' "$libdir"
    printf 'exec %q "$@"\n' "$out/$image.bin"
} > "$out/$image"
chmod +x "$out/$image"
cd "$caller"
"$out/$image" "$@"
