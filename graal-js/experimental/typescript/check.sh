#!/usr/bin/env bash
# One local check for changes to the TypeScript frontend. Run after the mx build.
set -euo pipefail
cd "$(dirname "$0")"
: "${MX_ALT_OUTPUT_ROOT:?Use an isolated mx output root}"
: "${MYNA_JAR:?Point MYNA_JAR at Myna 0.30.0}"
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$MX_ALT_OUTPUT_ROOT/ts-native}"
cargo fmt --check
cargo clippy --locked --all-targets -- -D warnings
cargo test --locked
TS_RELEASE=0 ./run.sh
./trufflecheck.py
TS_RELEASE=1 ./run.sh
