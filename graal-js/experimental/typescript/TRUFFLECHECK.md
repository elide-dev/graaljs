# Truffle checks for the TypeScript frontend

`./check.sh` runs [elide-dev/trufflecheck](https://github.com/elide-dev/trufflecheck/tree/v0.2.0)
between the debug and optimized integration tests. To repeat just the static check
after an edit, run `./trufflecheck.py` with the same environment. Run `./run.sh`
first when the Myna seam changes so the generated FFM classes are current.

The check recompiles 31 TypeScript implementation files under `java/` and
33 GraalJS integration files with Error Prone 2.51.0. It enables all 38 Truffle rules in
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

A new finding, compiler failure or stale baseline fails the check. There are no
TypeScript exceptions. The baseline tracks 79 existing engine diagnostics
by file, rule, exact trimmed source line and occurrence count. The original
51 were verified at `4f62a908c5e`.
Six findings cover the language, bytecode and parser integration points.

| File | Finding | Existing uses |
| --- | --- | --- |
| JavaScriptLanguage.java | [TruffleDeprecatedApi](https://github.com/elide-dev/graaljs/issues/161) | Two calls to Env.getSandboxPolicy |
| JavaScriptLanguage.java | [TruffleHostInterop](https://github.com/elide-dev/graaljs/issues/162) | Two embedding helper signatures accepting Context |
| BytecodeSourceUnit.java | [TruffleRestrictedApi](https://github.com/elide-dev/graaljs/issues/163) | One System.out call in the optional bytecode dump |
| GraalJSEvaluator.java | [TruffleNodeChildren](https://github.com/elide-dev/graaljs/issues/164) | Captured instrumented location for debugger scope lookup |

The CommonJS namespace marker extends coverage to `JSModuleNamespace.java`,
`PropertyGetNode.java` and `HasPropertyCacheNode.java`. The two property
caches account for 45 of the original 51 diagnostics, verified against their
unmodified sources at `4f62a908c5e`.

| Rule | PropertyGetNode | HasPropertyCacheNode | Total |
| --- | ---: | ---: | ---: |
| TruffleDeprecatedApi | 30 | 3 | 33 |
| TruffleLegacyProfile | 2 | 0 | 2 |
| TruffleChildWriteWithoutInsert | 2 | 2 | 4 |
| TruffleMutableNodeField | 1 | 1 | 2 |
| TruffleUncachedOnFastPath | 3 | 0 | 3 |
| TruffleMissingBoundary | 1 | 0 | 1 |
| **Total** | **39** | **6** | **45** |

[Issue #167](https://github.com/elide-dev/graaljs/issues/167) tracks child
writes and parent links. [Issue #168](https://github.com/elide-dev/graaljs/issues/168)
tracks the deprecated property access APIs.

Decorator metadata and parameter hints add 15 engine files to the check.
The same 28 diagnostics appeared in their unchanged sources at `865836b3a9d`.
[Issue #171](https://github.com/elide-dev/graaljs/issues/171) tracks their review.
Extending guards to initializers and returns adds `TypeHint.java`,
`ReturnNode.java` and `TypeHintNode.java` with no additional diagnostics.

| File | Existing diagnostics |
| --- | ---: |
| JSRealm.java | 10 |
| JSBytecodeRootNode.java | 8 |
| BytecodeTranslator.java | 5 |
| GraalJSTranslator.java | 3 |
| ClassDefinitionNode.java | 1 |
| ApplyDecoratorsToClassDefinitionNode.java | 1 |

The CommonJS loader is checked without exceptions. The branch addresses
[loading boundaries](https://github.com/elide-dev/graaljs/issues/165) and
[resolution tracing](https://github.com/elide-dev/graaljs/issues/166) locally.

If an upstream change removes a finding, verify the code and remove the matching
entry in `BASELINE`. For an analyzer upgrade, review both the rule inventory
and the diagnostics before changing the artifact pins.
