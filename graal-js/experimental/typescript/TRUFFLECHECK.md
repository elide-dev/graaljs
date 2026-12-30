# Trufflecheck and NullAway

Run the repository-wide Java check from `graal-js/`. Set `JAVA_HOME` to a
GraalVM JDK 25 with the Native Image SDK, set `MX_ALT_OUTPUT_ROOT` to an
isolated mx build directory and use the matching sibling Graal checkout.

```sh
experimental/typescript/trufflecheck.py --build
```

The build produces the parser, engine, TypeScript, GraalWasm,
test and benchmark distributions. It also runs the Truffle DSL processor.
Omit `--build` to reuse up-to-date distributions. The analysis pass runs javac
with annotation processing disabled and fresh temporary class directories.

The default check discovers tracked and non-ignored new Java files with Git.
It covers tests, benchmarks, standalone programs, the Maven demo and Myna
bindings. A full local checkout also checks the deprecated GraalNode bridge.
When `CI` is set or the Node suite is absent, the checker skips its sources,
build and classpath. The four javac passes share a package descriptor
where sources in separate passes belong to the same package. The total counts
each file once. The demo runs with its module descriptor on the module path.

For the parser, engine and TypeScript adapter alone, pass `--frontend`.
The frontend's `./check.sh` runs this subset between debug and release tests.

## Contracts

All 38 [Trufflecheck 0.2.0](https://github.com/elide-dev/trufflecheck/tree/v0.2.0)
rules and NullAway 0.14.4 run at error severity through Error Prone 2.51.0.
Language-only rules apply to the language implementation, including Node.js
guest nodes. Embedding tests, launchers and the Node.js host bootstrap
(`Options` and `GraalJSAccess`) use the host API. They run separately so that
guest restrictions on host access do not apply to them.

Each named package needs its own `@NullMarked` declaration in `package-info.java`.
The script fails if a marker is missing. Java's unnamed package has no package
descriptor, so the standalone pass supplies the top-level class names directly
to NullAway. JSpecify mode distinguishes `MemorySegment @Nullable []` (an
optional array) from `@Nullable Expression[]` (an array with optional elements).
Assertions can document proven invariants. Validate input explicitly whenever
the condition can fail in production. The host pass recognizes JUnit assertions
and JMH setup methods.

The Truffle DSL processor does not copy parameter nullability to generated
factories. NullAway treats `@GeneratedBy` classes as unannotated and checks
their handwritten constructors and children. Checked-in Myna bindings are
analyzed from source. The Rust build verifies nullable signatures when
regenerating them. JSpecify is a compile-time dependency, so embedders can
run without the annotation JAR.

There is no diagnostic baseline. Keep exceptions local to the affected
declaration, identify the rule and explain the invariant in source.

## Dependencies and output

mx supplies JSpecify 1.0.1. The script verifies each checker JAR's SHA-256
digest on every run. Trufflecheck and Error Prone use Myna's pins. The default
cache is `/build/caches/trufflecheck` where available or the XDG cache directory
otherwise. Set `TRUFFLECHECK_CACHE` to override it. On a cache miss, curl
retrieves the pinned artifacts from Elide Maven and Maven Central. For offline
use, populate the cache with the JARs listed in `trufflecheck.py` first.

Each pass writes diagnostics to `$MX_ALT_OUTPUT_ROOT/trufflecheck/<group>.log`.
Review the rule inventory and diagnostics before changing the artifact pins.
