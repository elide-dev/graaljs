#!/usr/bin/env bash
# Build one process-wide allocator for the test host. Oxc uses the host malloc.
set -euo pipefail
cd "$(dirname "$0")/.."
source ./toolchain.sh
: "${MX_ALT_OUTPUT_ROOT:?Use an isolated mx output root}"
: "${ELIDE_TOOLCHAIN_HOME:?The Elide toolchain is required for the shared allocator}"
archive="$ELIDE_TOOLCHAIN_HOME/sysroot/$ts_target/usr/lib/libmimalloc.a"
identity=$(sha256sum "$archive" bench/allocator.c bench/mimalloc.sh | sha256sum | cut -d' ' -f1)
out="$MX_ALT_OUTPUT_ROOT/ts-allocator/$identity"
if [[ ! -f "$out/libmimalloc.so" ]]; then
    mkdir -p "$out"
    scratch=$(mktemp -d)
    trap 'rm -r -- "$scratch"' EXIT
    "$ts_cc" -shared -march=haswell -flto=thin -fPIC bench/allocator.c -Wl,-z,defs -Wl,--whole-archive "$archive" -Wl,--no-whole-archive \
        -lpthread -ldl -lrt -lm -o "$scratch/libmimalloc.so"
    "$ts_bin/llvm-nm" -D "$scratch/libmimalloc.so" | grep -E ' T malloc$' >/dev/null
    mv "$scratch/libmimalloc.so" "$out/"
fi
realpath "$out/libmimalloc.so"
