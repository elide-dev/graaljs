# Trufflecheck and NullAway for the TypeScript frontend

`./check.sh` runs [elide-dev/trufflecheck](https://github.com/elide-dev/trufflecheck/tree/v0.2.0)
and NullAway between the debug and optimized integration tests. To run just the static check
without Cargo or the Myna generator, set `MX_ALT_OUTPUT_ROOT` to an isolated
build root and run the following from `graal-js/`.

```sh
mx build --dependencies GRAALJS_TYPESCRIPT,TRUFFLE_RUNTIME
experimental/typescript/trufflecheck.py
```

The check runs all 38 Trufflecheck rules and NullAway 0.14.4 with Error Prone
2.51.0. Each finding fails the check. The mx build runs the Truffle DSL
processor first. The analysis pass uses the compiled classes with annotation
processing disabled.

## Nullness contracts

NullAway runs in JSpecify mode on `@NullMarked` code. The marked packages under
`com.oracle.truffle.js` are `typescript`, `api`, `builtins.commonjs`,
`decorators`, `lang` and `nodes.module`. Unannotated reference types in these
packages default to non-null. Mark optional values with `@Nullable`. For
example, `MemorySegment @Nullable []` permits a missing array, while
`@Nullable Expression[]` permits holes in an existing array.

To add a package, put `@NullMarked` in its `package-info.java`, add the directory
to `MARKED_PACKAGES` in `trufflecheck.py` and remove its individual entries from
`ENGINE_SOURCES`. Each directory contributes all its direct Java sources.
Subpackages need their own declaration. The script checks the marker before
running javac. The other integration files still run through Trufflecheck.

The Truffle DSL processor does not copy parameter nullability to generated
factories. NullAway treats `@GeneratedBy` classes as unannotated and checks
the handwritten constructors and children. Generated Myna bindings, drivers
and tests are outside the analysis source list. Both language modules use
`requires static org.jspecify`, so embedders can run without the annotation JAR.

## Dependencies

mx supplies JSpecify 1.0.1. The script verifies the SHA-256 digest of each
checker JAR on every invocation. Trufflecheck and Error Prone use Myna's pins.
The script checks `TRUFFLECHECK_CACHE`, defaulting to
`/build/caches/trufflecheck` when available or the XDG cache directory otherwise.
On a cache miss, curl retrieves the pinned artifacts from Elide Maven and
Maven Central. For offline use, put the files named in `trufflecheck.py` in
that cache first. Full diagnostics go to
`$MX_ALT_OUTPUT_ROOT/ts-trufflecheck/javac.log`.

There is no diagnostic baseline. Keep exceptions
local to the declaration that needs them and explain the invariant in source.
For example, a combined property cache accepts two shapes with a common storage
location. A single-shape property getter cannot replace that guarded access.
The checks cover all four property cache classes, the language, context and
realm, module loaders, parser, bytecode root and TypeScript integration.

When updating the checker, review the rule inventory and diagnostics before
changing the artifact pins.
