# Testing GraalJS

GraalJS publishes tests that can be used to verify the correctness of commits.
A pull request against our codebase can only be accepted when all tests pass.

Before running tests, make sure you have finished rebuilding the suite.
```bash
cd graal-js
# build GraalJS only
mx build
# build GraalJS with GraalWasm
mx --dy /wasm build
```

## Test engines
Test runners for different externally published test sets are provided.

ECMAScript's official testsuite:
```bash
mx test262 gate
```

Tests provided by the V8 project:
```bash
mx testv8 gate
# to include wasm-related tests as well
mx --dy /wasm testv8 gate
```
See [Maintaining TestV8 Expectations](TestV8.md) for the workflow used when
triaging TestV8 failures and updating `graal-js/test/testV8.json`.

Nashorn tests:
```bash
mx testnashorn gate
```

All test runners should result in 0 (unexpected) failures.
Note that we maintain an ignore list of tests we know not to pass currently in `graal-js/test`.
A test not expected to pass typically means it tests a feature not yet supported by our engine.

```bash
# choose a specific test to run
mx test262 single=built-ins/Array/length.js
# or select multiple tests using regex
mx test262 regex='language/statements/with/.*'
```

This allows you to debug problems when working on the engine's codebase.
Use `mx -d ...` to connect with a debugger to this process.

## Unit tests
GraalJS is also published with its own unit tests.

```bash
# core unit tests
mx gate -t UnitTests
# WebAssembly interface tests
mx --dy /wasm gate -t WebAssemblyTests
```

This should result in a passing result as well (e.g. `OK (435 tests)`).

Consider contributing your own unittests when working on GraalJS.


### Test the Elide embedder clock

Build from the repository root with the matching Elide Graal checkout. Set `GRAAL_SOURCE` to that checkout when testing an unreleased API.
Set `JUNIT_CP` to the JUnit 4 and Hamcrest jars separated by a colon. The focused test runs against the Bazel outputs.
The restoration checks require a preinitialized JavaScript context and fail if the engine creates a fresh one.

```bash
bazelisk build //graal/graaljs:build
bin="$(bazelisk info bazel-bin)/external/+graal+graal"
out=$(mktemp -d)
cp="$out:$JUNIT_CP"
for jar in sdk/{COLLECTIONS,WORD,NATIVEIMAGE,POLYGLOT} truffle/TRUFFLE_{API,COMPILER,RUNTIME,XZ,ICU4J} regex/TREGEX graal-js/GRAALJS; do
    cp="$cp:$bin/$jar.jar"
done
main=com.oracle.truffle.js.test.interop.JSClockTest
javac -proc:none -cp "$cp" -d "$out" graal-js/src/com.oracle.truffle.js.test/src/com/oracle/truffle/js/test/interop/JSClockTest.java
java --enable-native-access=ALL-UNNAMED -cp "$cp" org.junit.runner.JUnitCore "$main"
flags=(-Dpolyglot.image-build-time.PreinitializeContexts=js,regex
       -Dpolyglot.image-build-time.PreinitializeAllowExperimentalOptions=true
       -Dpolyglot.js.temporal=true -Dpolyglot.js.performance=true)
java --enable-native-access=ALL-UNNAMED "${flags[@]}" -cp "$cp" "$main"
native-image -Ob -H:+UnlockExperimentalVMOptions -H:MaxRuntimeCompileMethods=17000 -H:-UnlockExperimentalVMOptions "${flags[@]}" -cp "$cp" -o "$out/clock-test" "$main"
"$out/clock-test"
```

## Java static analysis

With `JAVA_HOME` set to the GraalVM SDK and `MX_ALT_OUTPUT_ROOT` set to an
isolated build directory, run the repository-wide check from `graal-js/`.

```bash
experimental/typescript/trufflecheck.py --build
```

The check covers tests, tools and checked-in generated bindings. Full local
checkouts also include GraalNode. CI skips the deprecated suite.
See [Trufflecheck and NullAway](../../graal-js/experimental/typescript/TRUFFLECHECK.md)
for prerequisites, package annotations and the faster frontend check.

# Testing GraalNode.js

Before running tests, make sure you have finished rebuilding the suite.
```bash
cd graal-nodejs
mx build
```

To run the Node.js tests:
```bash
# Run a specific Node.js core test suite by suite name
mx testnode es-module
mx testnode parallel
mx testnode async-hooks

# Run a single test file directly
mx node test/parallel/test-stream2-transform.js

# If you need to run a test-suite that uses native addons, build them first
mx makeinnodeenv build-addons               # addons test-suite
mx makeinnodeenv build-js-native-api-tests  # js-native-api test-suite
mx makeinnodeenv build-node-api-tests       # node-api test-suite

# Run all graal-nodejs unit tests
mx gate -t UnitTests
```
