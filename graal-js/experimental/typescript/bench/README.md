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

The default compares typed erasure followed by GraalJS parsing with the
Oxc AST reader. Put input paths before `--modes`. To compare revisions, save
the reference binaries in a **new** directory. Keep the JDK, supporting
Graal libraries, processor affinity and input files fixed.

```sh
base="$MX_ALT_OUTPUT_ROOT/ts-$(git rev-parse --short HEAD)"
./bench/parse.py --snapshot "$base"
# After the edit, rebuild the engine if necessary and refresh the frontend.
TS_RELEASE=1 ./run.sh
./bench/parse.py flow.ts modules/async.mts modules/await.cts --base "$base" \
    --modes oxc --rounds 5 --batch 2000 --json "$MX_ALT_OUTPUT_ROOT/ts-compare.json"
```

For an ABI 9 baseline built at `e7a159147ba`, add
`--modes oxc --base-mime application/typescript+ir`. Only the historical JVM
receives the old MIME type. Using today's MIME on both builds would silently
select stripping on that baseline.

The JSON records binary digests, JVM flags and raw trials. Each comparison
checks that the source text hash matches across trials. Run `./check.sh` to
check semantics. The probe never executes the guest program.

## Compare each change with Elide

Use the same three trusted smoke programs for both runners. Run from
`graal-js/experimental/typescript` with the environment in the
[frontend guide](../README.md#quick-cycle). The native comparison requires
the Elide GraalVM and GNU toolchain.

```sh
export JAVA_HOME="$HOME/workspace/labs/WHIPLASH-main/.dev/toolchains/gvm/mise"
export PATH="$JAVA_HOME/bin:$PATH"
./check.sh
./svm/guest.sh
name="$MX_ALT_OUTPUT_ROOT/ts-$(git rev-parse --short HEAD)-$(date +%s)"
python3 bench/elide.py --guest "$MX_ALT_OUTPUT_ROOT/ts-guest/oxc-myna-O2.bin" \
    --json "$name-native.json" --profile-dir "$name-stacks"
python3 bench/parse.py --smoke "$HOME/workspace/labs/WHIPLASH-main" --jit \
    --batch 4000 --rounds 3 --json "$name-parse.json"
```

[elide.py](elide.py) uses the mise pin `1.7.0-rc.4+a98daf4`. It checks the
version and input hashes before executing `hello.ts`, `docs-discount.ts`
and `sample.mts` from the checkout's `tools/smoketests`. Use `--elide`
and `--root` for alternate paths. Omit `--guest` for just the reference
measurements. Each fresh process gets the original source or its JS control
in an isolated directory. Both execute as modules with identical stdout.
The comparison rotates launch order and reports 21-round medians. Wall time
and peak RSS come from uninstrumented launches. User instructions are
counted on separate launches. Optional stack profiles use additional
processes for the discount fixture. The release binary has limited symbols.

Compare TS minus JS **within each host** to estimate the incremental cost
of loading and executing a TS file. The dedicated guest executable and
Elide have different startup, GC, library and CLI costs. In particular,
the Myna C image links the Oxc shared library for both JS and TS launches.
Some library startup costs are therefore already in its JS control. Retain
the raw whole-process results alongside the deltas. Tiny wall and RSS
differences are susceptible to background work and page residency.

### First ABI 10 comparison

On Linux x86-64 with the optimized Haswell image, 21 rounds per host
and input, the median extra cost of TS over the matching JS program was
as follows. The first native trial used Myna FFM downcalls. The current
image uses Myna C imports. The Elide columns below come from the same run
as the C image. All numbers count user instructions per process.

| Fixture | Elide rc.4 extra | FFM guest extra | C guest extra | C guest reduction vs rc.4 |
|---|---:|---:|---:|---:|
| hello.ts | 104,490 | 226,259 | 42,259 | 59.6% |
| docs-discount.ts | 161,615 | 244,236 | 64,467 | 60.1% |
| sample.mts | 114,790 | 228,327 | 35,834 | 68.8% |

Linking the parser for both file types moves part of its cost into the JS
baseline. Across these programs the C guest used 65,434 to 77,845 fewer
instructions per complete TS launch than the FFM guest. The remaining
difference in the incremental numbers includes the higher JS startup cost.

| TS program | Elide → C guest instructions | Peak RSS (MiB) | Wall (ms) |
|---|---:|---:|---:|
| hello.ts | 9,705,350 → 8,027,281 | 44.44 → 66.53 | 11.09 → 8.27 |
| docs-discount.ts | 9,992,209 → 8,233,591 | 46.22 → 69.21 | 10.51 → 9.75 |
| sample.mts | 9,715,503 → 8,029,107 | 44.62 → 66.99 | 10.05 → 8.57 |

The dedicated image used 22–23 MiB more peak RSS. It ran Shenandoah while
the pinned Elide binary reported Serial GC. Wall-time interquartile ranges
overlapped on the busy host. Separate stack captures for docs-discount
showed substantial dynamic-loader and libc activity. Too few samples fell
in the parser to attribute the instruction difference to individual functions.

The previous JVM frontend at `e7a159147ba` is a separate control. In three
alternating C1 rounds with 2,500 parses per batch, the new reader allocated
163–312 fewer caller-thread Java bytes per parse. Instruction count fell
0.4% for arithmetic and 0.7% for functions. It rose 3.9% for flow and 2.1%
for the async module. ABI 11 addresses both instruction regressions.

### ABI 11 arena reuse and identifier interning

The Oxc baseline is `3432f14c98e`. Each C1 result is the median of three
alternating rounds of 2,500 uncached parses per batch. The last column
uses a separate paired run against the retired parser at `e7a159147ba`.

| Input | Instructions/parse | Java B/parse | Peak RSS MiB | Wall µs/parse | Instructions vs retired parser |
|---|---:|---:|---:|---:|---:|
| arithmetic.ts | 119,748 → 109,841 | 8,440 → 7,821 | 137.50 → 137.70 | 18.88 → 14.49 | −8.5% |
| functions.ts | 310,482 → 268,575 | 20,296 → 17,648 | 138.28 → 138.42 | 48.61 → 39.39 | −14.3% |
| flow.ts | 381,211 → 334,938 | 25,536 → 22,784 | 139.18 → 139.49 | 64.52 → 52.68 | −8.8% |
| async.mts | 382,084 → 348,059 | 30,995 → 28,091 | 139.02 → 138.86 | 56.80 → 54.22 | −7.1% |

Peak RSS stayed within 0.32 MiB of the Oxc baseline. The host was also
building native code, so wall times should be treated as provisional.
On flow.ts, both erasure modes used about 0.4% fewer instructions and
allocated 32 more Java bytes per parse than ABI 10.

#### Isolating identifier reuse

A separate control build set `OxcNames.MAX_LENGTH` to zero before adding
the array of full hashes. It kept arena reuse, source span reads, and the
shared Java and Truffle names passed to each new identifier and symbol.
The table compares that control with interning enabled. These are separate
C1 trials, with three rounds of 2,500 parses per batch for the four programs
and 400 for the generated inputs. The latter access 192 properties on
the same receiver, cycling through either four or 192 names, or construct
one object literal with 192 distinct keys. Each batch repeats its source.

| Input | Instructions/parse | Change | Java B/parse | Wall µs/parse |
|---|---:|---:|---:|---:|
| arithmetic.ts | 119,399 → 109,090 | −8.6% | 8,208 → 7,828 | 16.90 → 14.98 |
| functions.ts | 304,219 → 268,333 | −11.8% | 19,376 → 17,648 | 44.12 → 35.40 |
| flow.ts | 376,752 → 335,168 | −11.0% | 24,702 → 22,783 | 57.79 → 42.04 |
| async.mts | 368,508 → 348,151 | −5.5% | 29,532 → 28,091 | 52.24 → 39.73 |
| 4 property names | 2,845,460 → 2,110,774 | −25.8% | 111,405 → 74,448 | 280.66 → 172.26 |
| 192 property names | 2,845,501 → 2,284,872 | −19.7% | 111,405 → 91,825 | 308.90 → 208.53 |
| 192 literal keys | 1,423,739 → 1,418,906 | −0.3% | 81,496 → 80,249 | 119.22 → 134.43 |

The first interning implementation used the hash only to choose slots.
On the object with 192 distinct keys it used 3.1% more instructions
than the control. Testing the full hash before comparing equal-length
names brought that case to 0.3% below the control. Its wall median was
still higher. Exact UTF-16 text comparison remains mandatory on hits.

After the image build finished, five more rounds of 800 parses each on
the distinct-key object showed a similar instruction delta against the
no-cache control and a slower wall median (92.02 → 99.94 µs). Against
ABI 10 in a separate run, the same input improved from 1,661,334 to
1,397,234 instructions, 94,352 to 80,247 Java bytes and 130.13 to
101.38 µs per parse.

#### Tiered compilation

For a longer tiered JIT warmup, run the following with the ABI 10 snapshot.
Each invocation measured one input with CPU affinity set to 24, 26, 28 and 30.

```sh
./bench/parse.py arithmetic.ts functions.ts flow.ts modules/async.mts \
    --base "$base" --modes oxc --jit --batch 5000 --warmup 24 --rounds 3 \
    --json "$MX_ALT_OUTPUT_ROOT/ts-warm.json"
```

| Input | JIT instructions/parse | Java B/parse | Wall µs/parse |
|---|---:|---:|---:|
| arithmetic.ts | 90,117 → 54,809 | 6,272 → 5,624 | 12.65 → 10.63 |
| functions.ts | 164,628 → 145,320 | 16,286 → 14,038 | 16.12 → 21.02 |
| flow.ts | 240,387 → 176,560 | 19,520 → 16,895 | 20.34 → 17.30 |
| async.mts | 230,391 → 241,043 | 21,038 → 18,269 | 17.56 → 16.83 |

The tiered JVM allocated fewer Java bytes in all four examples. The
functions wall median rose 30.4% and async instructions rose 4.6%.
Process-wide instruction counts varied even in batches with zero reported
compiler milliseconds. In an earlier run, ABI 10 arithmetic ranged from
55,071 to 280,086 instructions per parse. The trials do not establish a
consistent tiered JIT speedup.

#### Native Image

The native comparison used 21 alternating rounds against the same Elide
rc.4 pin. Both hosts ran with guest compilation and native virtual threads.

| Fixture | Extra TS instructions, Elide → GraalJS | Total TS instructions | Peak RSS MiB | Wall ms |
|---|---:|---:|---:|---:|
| hello.ts | 110,498 → 37,215 | 9,718,895 → 8,035,586 | 43.71 → 66.32 | 7.98 → 7.41 |
| docs-discount.ts | 170,522 → 41,375 | 10,008,469 → 8,226,043 | 46.01 → 71.12 | 7.97 → 7.10 |
| sample.mts | 119,323 → 39,828 | 9,723,247 → 8,036,974 | 44.19 → 66.64 | 7.58 → 7.34 |

A single fresh launch cannot reuse an idle workspace across files.
Total GraalJS TS instructions stayed within 0.2% of the ABI 10 trial.
The dedicated image still used about 22–25 MiB more peak RSS than Elide.

## What each JVM measurement covers

* One fresh JVM per file, mode, build and round. Variants rotate order
  between rounds. `Context.parse` consumes a prebuilt, uncached source.
  Results include language dispatch and translation. They exclude guest
  evaluation, dependency loading and linking.
* By default two warmup batches precede five timed batches with counters
  disabled. Set `--warmup` to change the number of untimed batches.
  The table uses the median of each JVM's median time per parse. Java bytes
  measure allocations on the caller thread in the standard C1 run.
* `--jit` uses a tiered JVM with guest compilation enabled, compact object
  headers, Shenandoah, a virtual thread and the hermetic shared mimalloc.
  Java bytes then cover the whole JVM, because the platform allocation
  counter cannot isolate a virtual thread. Both variants exclude native
  allocation. `Context.parse` never runs the guest. Use `./run.sh --jit-check`
  or the no-argument native guest to verify actual Tier 2 compilation.
* `--smoke` parses the same TS and JS controls as the native comparison.
  The JVM measurements omit process startup and cannot be directly
  compared with the CLI totals. Do not mix C1 and JIT results in a series.
* A separate batch enables `perf stat -e instructions:u` via its control
  FIFO. This includes user-mode work on other JVM threads and counter
  handshakes. JVM startup and warmup run with counters off. The JSON
  fields `timing_compilation_ms` and `counting_compilation_ms` record
  process-wide compiler time from the JVM compilation management bean.
  Trials include all measured work, even when compilation was active.
* Peak RSS is the median of whole-process peaks including startup, warmup,
  timing and counting. A fraction of a MiB can easily come from the JVM.
  These figures do not estimate retained memory per parse.

## Historical measurements before the Oxc AST migration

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
