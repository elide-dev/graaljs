# Measuring uncached TypeScript parsing

Run from `graal-js/experimental/typescript` after the [local setup](../README.md#quick-cycle).
Use Linux with `perf stat` access to user-mode instructions, GNU `/usr/bin/time`
and a JDK with thread allocation accounting. The probe uses the same counter
control and RSS collection as [the GraalJS performance runner](../../../../ci/elide/perf/bench.py).

Build the optimized library and matching Java sources immediately before
each measurement or snapshot. The runner packages the existing binaries.
A debug-only build may leave an older release library in the Cargo cache.
The parser benchmark reads `x86_64-unknown-linux-gnu/release` under the Cargo
target directory. For source comparisons, use the same `ELIDE_TOOLCHAIN_HOME`
on both builds to keep the CPU, sysroot and linker settings fixed.

```sh
TS_RELEASE=1 ./run.sh
./bench/parse.py flow.ts modules/async.mts modules/generics.mts --rounds 5 --batch 2000 \
    --json "$MX_ALT_OUTPUT_ROOT/ts-ast.json"
./bench/parse.py flow.ts modules/async.mts modules/generics.mts --bci --rounds 5 --batch 2000 \
    --json "$MX_ALT_OUTPUT_ROOT/ts-bci.json"
```

The default compares typed erasure followed by GraalJS parsing with direct
Oxc lowering. Put input paths before `--modes`. To compare revisions, save
the reference binaries in a **new** directory. Keep the JDK, supporting
Graal libraries, processor affinity and input files fixed.

```sh
base="$MX_ALT_OUTPUT_ROOT/ts-$(git rev-parse --short HEAD)"
./bench/parse.py --snapshot "$base"
# After the edit, rebuild the engine if necessary and refresh the frontend.
TS_RELEASE=1 ./run.sh
./bench/parse.py flow.ts modules/async.mts modules/await.cts --base "$base" \
    --modes direct --rounds 5 --batch 2000 --json "$MX_ALT_OUTPUT_ROOT/ts-compare.json"
```

The JSON records binary digests, JVM flags and raw trials. Each comparison
checks that the source text hash matches across trials. Run `./check.sh` to
check semantics. The probe never executes the guest program.

## What each measurement covers

* One fresh JVM per file, mode, build and round. Variants rotate order
  between rounds. `Context.parse` consumes a prebuilt, uncached source.
  Results include language dispatch and translation. They exclude guest
  evaluation, dependency loading and linking.
* Two warmup batches precede five timed batches with counters disabled.
  The table uses the median of each JVM's median time per parse. Java bytes
  measure allocations on the caller thread, excluding the Rust arena.
* A separate batch enables `perf stat -e instructions:u` via its control
  FIFO. This includes user-mode work on other JVM threads and counter
  handshakes. JVM startup and warmup run with counters off.
* Peak RSS is the median of whole-process peaks including startup, warmup,
  timing and counting. A fraction of a MiB can easily come from the JVM.
  These figures do not estimate retained memory per parse.

## Local observations

GraalVM 25.7.0-elide.17 on Linux x86-64 under WSL, AMD Ryzen 9 9950X3D2,
CPUs 6, 8, 10 and 12. Five rounds of 2,000 parses per batch. JVM settings
include synchronous C1 compilation, Serial GC, a 64–256 MiB heap and disabled
guest compilation. Compare within a row. Different JVM settings make the
[earlier benchmarks](../README.md#local-parse-benchmarks) a separate series.

### Direct parsing before and after module and type support

The baseline is `15e0b10ee51`. The new goal selection gives a source with
ambiguous top-level `await(42)` a single successful Oxc module parse. The
other inputs serve as controls. Generics had no direct baseline.

| Interpreter | Input | Instructions/parse | Wall µs/parse | Peak MiB | Java B/parse |
|---|---|---:|---:|---:|---:|
| AST | await.cts | 157,893 → 145,852 | 10.22 → 9.70 | 138.28 → 138.07 | 13,185 → 13,185 |
| AST | async.mts | 381,603 → 381,742 | 23.85 → 23.93 | 138.88 → 139.25 | 31,226 → 31,228 |
| AST | flow.ts | 393,193 → 393,263 | 25.16 → 25.00 | 139.53 → 139.45 | 26,232 → 26,232 |
| Bytecode | await.cts | 220,220 → 206,300 | 16.59 → 16.36 | 141.90 → 142.11 | 13,652 → 13,659 |
| Bytecode | async.mts | 528,455 → 527,836 | 36.01 → 36.91 | 143.04 → 142.94 | 27,472 → 27,472 |
| Bytecode | flow.ts | 607,826 → 607,883 | 41.73 → 41.01 | 142.48 → 142.83 | 30,257 → 30,256 |

### Typed erasure → direct parsing on the same frontend

These pairs compare parser paths within the new feature set. They measure
the cost of producing retained type information with each path. The generic
rows include the bounded scratch space added for validating type trees.

| Interpreter | Input | Instructions/parse | Wall µs/parse | Peak MiB | Java B/parse |
|---|---|---:|---:|---:|---:|
| AST | generics.mts | 652,623 → 423,196 | 44.18 → 27.96 | 139.37 → 138.95 | 48,268 → 31,932 |
| AST | async.mts | 487,979 → 381,792 | 35.79 → 23.92 | 139.62 → 139.29 | 37,577 → 31,228 |
| AST | flow.ts | 486,012 → 393,263 | 38.16 → 28.35 | 139.88 → 139.34 | 31,922 → 26,232 |
| Bytecode | generics.mts | 796,348 → 569,658 | 65.77 → 44.23 | 143.53 → 142.71 | 47,593 → 31,254 |
| Bytecode | async.mts | 628,594 → 527,905 | 51.04 → 39.62 | 143.29 → 142.57 | 33,824 → 27,469 |
| Bytecode | flow.ts | 688,523 → 608,030 | 53.91 → 42.85 | 143.28 → 142.75 | 36,080 → 30,257 |

### Shared names and native output storage

Against the direct parser at `26957aa413b`, this pass interns identifier and
property names within a parse, starts function operand stacks with four
slots and places native output pointers in one aligned allocation. The
earlier tables and these trials were run separately. Use the paired baselines.

| Interpreter | Input | Instructions/parse | Wall µs/parse | Peak MiB | Java B/parse |
|---|---|---:|---:|---:|---:|
| AST | flow.ts | 393,629 → 368,237 | 25.59 → 25.80 | 139.26 → 139.09 | 26,232 → 25,736 |
| AST | async.mts | 381,872 → 376,295 | 25.40 → 26.08 | 139.12 → 138.92 | 31,228 → 31,210 |
| AST | await.cts | 145,868 → 143,375 | 9.96 → 9.98 | 138.16 → 138.00 | 13,185 → 13,185 |
| AST | generics.mts | 423,011 → 416,133 | 27.70 → 26.38 | 139.17 → 138.66 | 31,937 → 31,532 |
| Bytecode | flow.ts | 607,973 → 567,786 | 45.76 → 40.97 | 142.84 → 142.73 | 30,257 → 29,759 |
| Bytecode | async.mts | 527,654 → 518,208 | 41.37 → 39.13 | 142.67 → 142.55 | 27,474 → 27,456 |
| Bytecode | await.cts | 207,370 → 205,558 | 17.23 → 15.79 | 141.63 → 141.59 | 13,659 → 13,652 |
| Bytecode | generics.mts | 569,380 → 560,801 | 45.50 → 43.38 | 142.70 → 142.57 | 31,257 → 30,859 |

Instructions fell in all eight comparisons. The bytecode medians were faster
on all four files. AST time rose on three inputs, most visibly on `async.mts`
(+2.7%). The largest measured RSS change was 0.51 MiB. These short runs
do not establish a reliable memory reduction or a suite-wide speedup.
