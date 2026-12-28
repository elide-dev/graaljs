# Truffle checks for the TypeScript frontend

`./check.sh` runs [elide-dev/trufflecheck](https://github.com/elide-dev/trufflecheck/tree/v0.2.0)
between the debug and optimized integration tests. To repeat just the static check
after an edit, run `./trufflecheck.py` with the same environment. Run `./run.sh`
first when the Myna seam changes so the generated FFM classes are current.

The check recompiles the implementation under `java/` and the nine GraalJS
integration files with Error Prone 2.51.0. It enables all 38 Truffle rules in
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
TypeScript exceptions. The baseline tracks six existing engine diagnostics at
`4f62a908c5e` by file, rule, exact trimmed source line and occurrence count.

| File | Finding | Existing uses |
| --- | --- | --- |
| JavaScriptLanguage.java | [TruffleDeprecatedApi](https://github.com/elide-dev/graaljs/issues/161) | Two calls to Env.getSandboxPolicy |
| JavaScriptLanguage.java | [TruffleHostInterop](https://github.com/elide-dev/graaljs/issues/162) | Two embedding helper signatures accepting Context |
| BytecodeSourceUnit.java | [TruffleRestrictedApi](https://github.com/elide-dev/graaljs/issues/163) | One System.out call in the optional bytecode dump |
| GraalJSEvaluator.java | [TruffleNodeChildren](https://github.com/elide-dev/graaljs/issues/164) | Captured instrumented location for debugger scope lookup |

The CommonJS loader is checked without exceptions. The branch addresses
[loading boundaries](https://github.com/elide-dev/graaljs/issues/165) and
[resolution tracing](https://github.com/elide-dev/graaljs/issues/166) locally.

If an upstream change removes a finding, verify the code and remove the matching
entry in `BASELINE`. For an analyzer upgrade, review both the rule inventory
and the diagnostics before changing the artifact pins.
