#!/usr/bin/env bash
# Sourced from the frontend directory by run.sh and check.sh.
ts_target=x86_64-unknown-linux-gnu
# Standalone checks regenerate the native bindings. Cargo consumers use the
# checked-in files without requiring the frontend generator toolchain.
export GRAALJS_TS_GENERATE=${GRAALJS_TS_GENERATE:-check}
ELIDE_TOOLCHAIN_HOME=$(../../../ci/elide/bin/native-toolchain)
export ELIDE_TOOLCHAIN_HOME

if [[ -n ${JAVA_HOME:-} ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi

# Use the project's nightly even if the bundle's beta rust/bin is on PATH.
if command -v rustup >/dev/null; then
    ts_channel=$(sed -n 's/^channel = "\(.*\)"/\1/p' rust-toolchain.toml)
    export RUSTUP_TOOLCHAIN="$ts_channel"
    ts_rustc=$(rustup which rustc)
    export PATH="${ts_rustc%/*}:$PATH"
fi

if [[ -n ${ELIDE_TOOLCHAIN_HOME:-} ]]; then
    ts_bin=$(cd "$ELIDE_TOOLCHAIN_HOME/bin" && pwd -P)
    ts_cc="$ts_bin/$ts_target-clang"
    # A rustflags environment override silently disables the Cargo target flags.
    if [[ -n ${RUSTFLAGS:-} || -n ${CARGO_ENCODED_RUSTFLAGS:-} ]]; then
        echo "Unset RUSTFLAGS and CARGO_ENCODED_RUSTFLAGS to use the Elide target flags" >&2
        exit 1
    fi
    ts_llvm=$(rustc -vV | sed -n 's/^LLVM version: \([0-9]*\).*/\1/p')
    ts_clang=$("$ts_cc" --version | sed -n 's/.*clang version \([0-9]*\).*/\1/p')
    ts_lld=$("$ts_bin/ld.lld" --version | sed -n 's/^LLD \([0-9]*\).*/\1/p')
    if [[ -z $ts_llvm || $ts_llvm != "$ts_clang" || $ts_llvm != "$ts_lld" ]]; then
        echo "LLVM major mismatch between rustc ($ts_llvm), Clang ($ts_clang) and LLD ($ts_lld)" >&2
        exit 1
    fi
    export PATH="$ts_bin:$PATH"
    # Separate host and target linker selection. Host proc macros and build
    # scripts use the same hermetic driver without target ISA or LTO flags.
    export CARGO_HOST_LINKER="$ts_cc"
    export CARGO_TARGET_X86_64_UNKNOWN_LINUX_GNU_LINKER="$ts_cc"
    export CC_x86_64_unknown_linux_gnu="$ts_cc" CXX_x86_64_unknown_linux_gnu="$ts_cc++"
    export AR_x86_64_unknown_linux_gnu="$ts_bin/llvm-ar"
fi
