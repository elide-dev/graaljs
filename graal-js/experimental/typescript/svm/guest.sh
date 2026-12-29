#!/usr/bin/env bash
# Build the opt-in Native Image with the entire guest, Truffle JIT and Myna C bindings.
# TS_IMAGE_OPT=2 (default) builds the benchmark image. Use TS_IMAGE_OPT=b for quick checks.
# No arguments runs the Tier 2 tests. File arguments evaluate trusted .ts, .mts or .mjs modules.
set -euo pipefail
caller=$PWD
cd "$(dirname "$0")/.."
source ./toolchain.sh
: "${JAVA_HOME:?Use the Elide GraalVM with Shenandoah and continuations}"
: "${MX_ALT_OUTPUT_ROOT:?Use the mx output root containing GRAALJS_TYPESCRIPT and TRUFFLE_RUNTIME}"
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
cp=$(cd ../.. && mx classpath GRAALJS_TYPESCRIPT TRUFFLE_RUNTIME)
allocator=$(./bench/mimalloc.sh)
if [[ -n ${TS_HOST_ARCHIVE:-} ]]; then
    archive=$(realpath -e "$TS_HOST_ARCHIVE")
    link=("-H:NativeLinkerOption=$archive")
else
    : "${MYNA_JAR:?Point MYNA_JAR at Myna 0.31.0 or supply TS_HOST_ARCHIVE}"
    cargo build --quiet --release --config .cargo/elide-lto.toml --locked
    libdir=$(realpath "$CARGO_TARGET_DIR/$ts_target/release")
    link=("-H:NativeLinkerOption=-L$libdir" -H:NativeLinkerOption=-lgraaljs_typescript)
fi
./svm/bridge.sh "$cp" "$tmp/bridge.jar"
pkg=com.oracle.truffle.js.typescript
main=OxcGuest
features="$pkg.OxcImage\$Register"
preinit=()
if [[ -n ${TS_PREINIT_LIBRARY:-} ]]; then
    main=PreinitGuest
    image+=-preinit
    features+=",$pkg.guest.PreinitGuest\$Register"
    printf %s 'function bakedAdd(n: number): number { return n + bakedAnswer; } bakedAdd' > "$tmp/baked.tsx"
    preinit=("-J-Dgraaljs.test.hostLibrary=$(realpath -e "$TS_PREINIT_LIBRARY")"
        -Dpolyglot.image-build-time.PreinitializeContexts=js,ts,regex
        -Dpolyglot.image-build-time.PreinitializeAllowExperimentalOptions=true -Dpolyglot.ts.type-hints=true
        "-Dpolyglot.image-build-time.PreinitializeSources=ts:$tmp/baked.tsx")
fi
javac -proc:none -Xlint:unchecked,rawtypes -Werror -d "$tmp/classes" -cp "$cp" "svm/guest/$main.java"

cd "$tmp"
native-image "-O$opt" -march=haswell -J-Xmx16g --parallelism=12 --gc=shenandoah \
    -H:+UnlockExperimentalVMOptions -H:+VMContinuations -H:+VMContinuationsWithRuntimeCompilation \
    -H:+LazyDeoptimization -H:MaxRuntimeCompileMethods=17000 \
    "-H:CCompilerPath=$ts_cc" "-H:NativeLinkerOption=--ld-path=$ts_bin/ld.lld" \
    "${link[@]}" -H:-UnlockExperimentalVMOptions \
    --enable-native-access=ALL-UNNAMED -J--enable-native-access=ALL-UNNAMED \
    "--features=$features" "${preinit[@]}" "--initialize-at-run-time=$pkg.TypeScript\$Native" \
    -cp "$tmp/classes:$tmp/bridge.jar:$cp" -o "$tmp/$image.bin" "$pkg.guest.$main" > "$out/$image.log" 2>&1 || {
        tail -80 "$out/$image.log" >&2
        exit 1
    }
mv "$tmp/$image.bin" "$out/"
# Environment variables must expand when running the generated launcher.
# shellcheck disable=SC2016
{
    printf '#!/usr/bin/env bash\nset -euo pipefail\n'
    printf 'export LD_PRELOAD=%q${LD_PRELOAD:+:$LD_PRELOAD}\n' "$allocator"
    if [[ -z ${TS_HOST_ARCHIVE:-} ]]; then
        printf 'export LD_LIBRARY_PATH=%q${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\n' "$libdir"
    fi
    printf 'exec %q "$@"\n' "$out/$image.bin"
} > "$out/$image"
chmod +x "$out/$image"
cd "$caller"
if [[ $main == PreinitGuest ]]; then
    "$out/$image" js
    "$out/$image" ts
else
    "$out/$image" "$@"
fi
