# Profile and compare GraalJS changes

Run these commands at the repository root. Ranking needs only Python and local testsuite results. The benchmark uses Python 3.11+, a configured GraalJS mx checkout with its sibling Graal imports, a supported JDK, Linux perf with access to user instructions, and GNU time at `/usr/bin/time`. Use a GraalVM JDK with `native-image` for native comparisons. Set `JAVA_HOME` consistently with the JDK used for mx.

## Pick a target

```sh
P=ci/elide/perf
python3 "$P/rank.py" --sort extra
python3 "$P/rank.py" --suite test262 --group built-ins/RegExp/property-escapes/generated
python3 "$P/rank.py" --suite node-api --group buffer
```

By default the tool reads the newest unfiltered JS hardware comparison under `~/workspace/testsuite/.harness/comparisons`. Use `--testsuite PATH --run ID` to pin the inputs or select a focused run. It keeps cases with successful, complete process measurements for Elide, Node and Bun. Extra instructions are the positive excess over the more expensive peer, summed across cases. A large family may share a setup cost or harness operation. Inspect the actual cases and their profiles before choosing an engine change.

## Screen one change

Take a baseline on the target branch before editing. Use a separate cache directory for each checkout and toolchain.

```sh
export MX_ALT_OUTPUT_ROOT=/build/caches/mx/graaljs/my-experiment
B="$MX_ALT_OUTPUT_ROOT/cycles"
python3 "$P/bench.py" snapshot "$B/base.jar"

# Edit one or more files, then repeat the quick comparison.
SOURCE=graal-js/src/com.oracle.truffle.js/src/com/oracle/truffle/js/builtins/ArrayPrototypeBuiltins.java
python3 "$P/bench.py" compare "$B/base.jar" push push-single --source "$SOURCE" --rounds 1
python3 "$P/bench.py" compare "$B/base.jar" push push-object --source "$SOURCE" --jit
```

Each `--source` compiles an edited Java unit and its Truffle DSL nodes into a temporary classpath overlay on the saved JAR. Include every changed unit. Use a full build for new or removed classes, changes to generated factories or signatures, resources, startup measurements, and final verification. Keep dependency revisions fixed since both sides use the current Truffle, ICU and Regex libraries.

Available cases include `points`, `uri`, `temporal`, `utc`, `intl`, `push`, `push-single` and `push-object`. To add a case, pass a trusted local `.js` file or add one in `cases/`. The script must evaluate to a function that checks its results, throws on errors, and returns a deterministic integer checksum on each call. Keep inputs representative of the motivating profile. Include a control that exercises a different path.

## Verify the result

```sh
python3 "$P/bench.py" snapshot "$B/change.jar"
python3 "$P/bench.py" compare "$B/base.jar" push push-single push-object --candidate "$B/change.jar" --bci --rounds 5
python3 "$P/bench.py" image "$B/base.jar" "$B/base"
python3 "$P/bench.py" image "$B/change.jar" "$B/change"
python3 "$P/bench.py" compare "$B/base" push push-single push-object --native --candidate "$B/change" --rounds 5 --json "$B/warm.json"
python3 "$P/bench.py" compare "$B/base" push utc intl --native --candidate "$B/change" --cold --rounds 7 --json "$B/cold.json"
```

With no `--source` or `--candidate`, JVM comparisons build the working tree. Snapshots and images require fresh output names. Reuse both native executables across cases, rebuilding when the probe or dependencies change. Native images use `-O2 -march=haswell` on x86-64, matching Elide and the TypeScript library. Other architectures retain `-march=native`.

On Linux x86-64, [native-toolchain](../bin/native-toolchain) looks for `ELIDE_TOOLCHAIN_HOME_LOCAL`, `ELIDE_TOOLCHAIN_HOME`, Elide's pinned 2026.12.5 mise install and then `elide-toolchain` on PATH. With a bundle, the image uses its GNU Clang driver and LLD with ThinLTO. Without one it uses Native Image's normal tool selection. An explicitly selected incomplete bundle fails the build. Build both sides with the same toolchain and CPU target.

* Every round runs a fresh process per side, alternating order. Tables compare medians. Positive savings mean less time, memory or work. JSON includes each sample and SHA-256 hashes for the engine artifacts, workloads and any source overlays.
* Warm runs execute one unmeasured batch, then one measured batch of the same size. Hardware instructions cover user-space work across process threads during the perf control window. Wall time and calling-thread allocations cover the measured batch. Peak RSS always covers the whole process, including startup, warmup and compilation.
* `--cold` runs the workload once with startup and teardown included. Use this for first-use costs such as `utc` and `intl`. Cold runs omit allocation tracking.
* Guest compilation defaults off for quick JVM screening and on for native images. Use `--jit` or `--no-jit` to override it and `--bci` to exercise the bytecode interpreter. The JVM limits host compilation to tier 1. Warm JIT runs use synchronous guest compilation. Increase `--batch` until repeated results stabilize. Compilation can still occur in the measured window.
* Heap limit is 512 MiB, active processor count is four, and the environment uses UTC and the C locale. A standalone GraalJS result only measures the engine. Recheck the original workload in Elide when an integrated build is available.

Before adoption, check both cold and warm behavior, repeat noisy results, run relevant correctness tests and CI, and compare neighboring workloads. If the hot path belongs in Graal or Elide runtime, file a reproducer with the comparison ID, builds, measurement scope and before/after evidence.

Run the offline reporting tests with `python3 -B -m unittest discover -s ci/elide/perf`.

## Fixed work on a busy host

Use the same workload, round count and batch size for both engines. Start with the interpreter and then add synchronous JIT. For the production scheduling comparison use a separate run with `--jit --background`.

```sh
python3 "$P/bench.py" compare "$B/base" points regexp-source --native --candidate "$B/change" --no-jit --rounds 7 --batch 4 --json "$B/interpreter.json"
python3 "$P/bench.py" compare "$B/base" points regexp-source --native --candidate "$B/change" --jit --no-background --rounds 7 --batch 4 --json "$B/sync.json"
```

The paired columns report the median of `1 - candidate / baseline` for retired user instructions and its median absolute deviation (MAD) in percentage points. A single pair has no spread estimate. The other columns compare the medians of each build separately. The JSON records fractional savings, round numbers and the compilation mode. The probe rejects inconsistent checksums and counters without 100% reported coverage.

Instructions and allocation counts are less sensitive to other workloads than elapsed time. They still include work such as GC or compilation that falls inside the measurement window. Synchronous compilation makes that work more repeatable. Check the spread, the individual pairs and an unchanged control before attributing small differences to the patch. Recheck timing on a quiet machine.
