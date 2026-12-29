# Truffle checks for the TypeScript frontend

`./check.sh` runs [elide-dev/trufflecheck](https://github.com/elide-dev/trufflecheck/tree/v0.2.0)
between the debug and optimized integration tests. To run just the static check
without Cargo or the Myna generator, set `MX_ALT_OUTPUT_ROOT` to an isolated
build root and run the following from `graal-js/`.

```sh
mx build --dependencies GRAALJS_TYPESCRIPT,TRUFFLE_RUNTIME
experimental/typescript/trufflecheck.py
```

The check recompiles 33 TypeScript implementation files under `java/` and
36 GraalJS integration files with Error Prone 2.51.0. It enables all 38 Truffle rules in
0.2.0, including the two opt-in rules, with `com.oracle.truffle.js` as the
language scope. The host CLI, benchmark, tests, generated bindings and unrelated
engine files are outside this scope. The preceding build runs the Truffle DSL
processor with warnings as errors. The analysis pass uses those compiled classes
with annotation processing disabled.

JARs use the same SHA-256 pins as Myna and are verified on every invocation.
The script checks `TRUFFLECHECK_CACHE`, defaulting to
`/build/caches/trufflecheck` when available or the XDG cache directory otherwise.
On a cache miss, curl retrieves the two pinned artifacts from Elide Maven and
Maven Central. For offline use, put the files named in `trufflecheck.py` in
that cache first. Full diagnostics go to
`$MX_ALT_OUTPUT_ROOT/ts-trufflecheck/javac.log`.

All 38 rules run as errors. There is no diagnostic baseline. Keep exceptions
local to the declaration that needs them and explain the invariant in source.
For example, a combined property cache accepts two shapes with a common storage
location. A single-shape property getter cannot replace that guarded access.
The checks cover all four property cache classes, the language, context and
realm, module loaders, parser, bytecode root and TypeScript integration.

When updating the checker, review the rule inventory and diagnostics before
changing the artifact pins.
