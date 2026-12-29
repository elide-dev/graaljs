#!/usr/bin/env bash
# One local check for changes to the TypeScript frontend. Run after the mx build.
set -euo pipefail
cd "$(dirname "$0")"
source ./toolchain.sh
: "${MX_ALT_OUTPUT_ROOT:?Use an isolated mx output root}"
: "${MYNA_JAR:?Point MYNA_JAR at Myna 0.31.0}"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$MX_ALT_OUTPUT_ROOT/ts-native}"
# Share the testsuite's Bun oracle when available. An explicitly empty TS_BUN skips it.
bun_version=1.5.0
oracle="${MISE_DATA_DIR:-$HOME/.local/share/mise}/installs/bun/$bun_version/bin/bun"
if [[ -z ${TS_BUN+x} && -x "$oracle" ]]; then
    export TS_BUN="$oracle"
fi
if [[ -n ${TS_BUN:-} && "$("$TS_BUN" --version)" != "$bun_version" ]]; then
    echo "TS_BUN must select Bun $bun_version for module comparisons" >&2
    exit 1
fi
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
python3 test/layout_test.py
TS_RELEASE=0 ./run.sh
./trufflecheck.py
TS_RELEASE=1 TS_CHECK_HINTS=1 ./run.sh
(cd ../.. && mx build --dependencies GRAALJS_TYPESCRIPT,TRUFFLE_RUNTIME)
./package-test.sh "$CARGO_TARGET_DIR/$ts_target/release/libgraaljs_typescript.so"
if [[ -n $ELIDE_TOOLCHAIN_HOME ]]; then
    python3 check-lto.py
    TS_RELEASE=1 ./run.sh --jit-check
fi
