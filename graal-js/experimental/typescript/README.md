# Experimental TypeScript frontend for GraalJS

This standalone Truffle language accepts explicit `ts` sources. The Oxc and
Myna dependencies, wire format, IR decoder and TypeScript tests live here.
The engine exposes generic hooks for translated scripts, ES module records,
CommonJS wrappers and rebuilding parser IR on bytecode updates. The ordinary GraalJS build
has no Rust, Myna or TypeScript dependency.

## Quick cycle

Use Linux x86-64, a JDK 25 on PATH, mx, Rust with Cargo, Python 3 and a sibling
Graal checkout at the suite pin. The toolchain follows Elide runtime
`c0e1d3ff73` with Myna 0.30.0 and elide-tools/oxc 0.163.0 at `0c45df6e8`.
Set MYNA_JAR to the absolute path of the generator from Elide's toolchain.
From the graal-js suite directory run the following.

```sh
export MX_ALT_OUTPUT_ROOT=/build/caches/mx/graaljs/ts-spike
export CARGO_TARGET_DIR=/build/caches/cargo/graaljs-ts
mx build --dependencies GRAALJS,TRUFFLE_RUNTIME
cd experimental/typescript
./run.sh example.ts --strip
./run.sh example.ts
./run.sh example.ts --inspect
./run.sh direct.ts --ir
./run.sh functions.ts --ir
./run.sh flow.ts --ir
./run.sh modules/entry.mts --entry
./run.sh modules/async.mts --entry
```

All seven executions print 42. The functions example updates two independent
closures. The flow example sums positive values from an array of objects
using a typed arrow and a loop. The module example uses an extensionless
ES import and a CommonJS dependency. The async example checks that
`require("./math.mts")` and `await import("./math")` see one namespace,
then reads a CommonJS default export. `--entry` enables host file access for
dependency loading. Use it only on trusted programs. Inspection prints the type tree and three
numeric guard candidates without executing the program. After frontend changes,
rerun just the last command of interest. Cargo generates Rust ABI checks and
Java FFM bindings from `typescript.seam`. The runner compiles the adapter against
the local engine and enables native access for this JVM.

```sh
./run.sh
./check.sh
NODE_TS_FIXTURES="$HOME/workspace/testsuite/suites/node/test/fixtures/typescript" ./check.sh
```

The no-argument runner tests direct IR, strip and typed modes on the AST and bytecode
interpreters. The optional fixture path adds parse-only checks on nine supported
and five unsupported or invalid Node inputs in strip and typed modes.

The version pinned by the comparison suite is Bun 1.5.0. `./check.sh` uses
the local mise installation when available. Set `TS_BUN` to an absolute path
to select another copy of the same version, or to an empty value to skip
the subprocess checks. `TS_ELIDE` optionally points to an Elide executable
for the shared explicit-suffix cases. Ordinary integration tests always
exercise both interpreters against fixed expectations.

```sh
TS_BUN="$HOME/.local/share/mise/installs/bun/1.5.0/bin/bun" \
TS_ELIDE="$HOME/workspace/labs/WHIPLASH-main/.dev/artifacts/native/elide/elide" ./check.sh
```

## Checks before extending the grammar

`./check.sh` checks Rust formatting, Clippy with warnings as errors, native
tests and the Java integration suite against both debug and optimized native
libraries. It also runs [Trufflecheck](TRUFFLECHECK.md) on the frontend and
ten engine integration files. Changes to the reviewed engine diagnostics
or any new findings fail the check. The script runs locally after the mx
build. It is independent of the default JS build and CI. For rapid iteration,
`./run.sh` runs just the Java suite against one build. Test sources are separate from the runner.

| Contract | Evidence |
| --- | --- |
| Only the Rust seam handles raw pointers | Crate lint policy and Clippy require explicit, documented unsafe blocks. |
| Native and JVM bindings agree | Myna layout assertions, startup fingerprint comparison and a mismatch test. A native fixture fixes the numeric wire tags and operand order. |
| A parse owns its output independently | Native tests discard input before reading records, check empty results on errors, and free both successful and diagnostic buffers. Four JVM workers compare metadata across 400 independent parses per build. |
| Record decoding checks structure | BoundaryTest injects unknown tags, partial stacks, truncated results, invalid counts, parent indices, broken scope nesting, mismatched arity and UTF-8 boundaries. |
| JS behavior agrees on the tested subset | FrontendTest compares 320 arithmetic programs with ordinary GraalJS on each interpreter, including NaN, infinity and signed zero. It also checks lexical scope, option guards, invalid syntax and source offsets. |
| Functions preserve lexical state | FunctionTest compares with a separate JS realm using eager and lazy AST translation and bytecode execution. It covers shadowing, hoisting, mutable captures, argument order, missing arguments, temporal dead zones and writes to constants. |
| Control flow and property operations preserve JS behavior | FlowTest compares 125 programs per eager AST, lazy AST and bytecode configuration. Cases include per-iteration captures, lexical `this`, short-circuit evaluation, receiver binding, evaluation order, Unicode strings and arrow name inference. It also checks thrown values, error classes and retained type spans. |
| Bytecode updates use the right parser | FunctionTest upgrades three live roots to complete instrumentation and calls the existing closure again. BytecodeSourceUnitTest exercises the generic handoff with a display source that cannot be parsed as JS. |
| Type information cannot change execution | Hints are descriptive. Tests pass a string to a number-annotated function and check JS concatenation. |
| Module graphs preserve identity and ordering | ModuleTest compares paired JS and TS graphs, cycles, live exports, strictness, import.meta, errors, and denied I/O. ResolutionTest checks actual file paths, URI-only entries, source fallbacks, mixed JS graphs and unused imports. |
| CommonJS uses the realm cache | CommonJSTest checks wrapper bindings, delayed and detached resolution, top-level returns, partial exports in cycles, retries after throws and shared identity across import and require. |
| Async modules honor dependency order | AsyncModuleTest checks promise jobs, import options, syntax errors, rejected evaluations, mixed-language graphs, shared sources in independent contexts and bytecode updates. |
| Synchronous loads never start a static graph with top-level await | RequireModuleTest checks early CommonJS and ES side effects, retries after successful async import, cycles, cached errors and live namespace identity. |
| No fallback in direct mode | Unsupported direct syntax raises a guest syntax error, including syntax accepted by strip mode. |

For each new syntax form, add a positive execution comparison, an invalid
or unsupported neighbor and a source-range test. Add a native record test
for new opcodes and a malformed record test for new decoder states. Update
`typescript.seam` and bump the module ABI for any change in wire meaning.
Myna fingerprints alone cannot describe how a tag is interpreted.

### Failure and ownership rules

The input belongs to the Java caller. Direct lowering transfers one arena
only on success. Strip and typed parsing transfer one boxed byte slice for
either a successful result or a syntax diagnostic. Java releases each in a
finally block. Negative statuses indicate bridge failures. They must not be
reported as guest syntax errors. Rust catches unwinding parser panics at the
boundary. This does not protect against stack exhaustion, process aborts,
out-of-memory failures or a faulty native library returning invalid pointers.
Use trusted inputs. The combined 128-level scope and expression limit applies
during direct lowering, after parsing. It does not bound Oxc parser recursion.

## Direct parser path

Select `application/typescript+ir` for direct parsing. The CLI uses `--ir` for
isolated evaluation and `--entry` for file execution with GraalJS CommonJS
enabled. Unsupported syntax is a guest syntax error without a strip retry.

| Area | Direct support |
| --- | --- |
| Declarations | Named ordinary and async functions at script or function-body level, including nested and forward declarations. Single-name `const` and `let` bindings, including uninitialized `let`. |
| Scopes | Braced blocks, shadowing, captures across multiple functions and mutable captured bindings. |
| Functions | Simple positional parameters, optional return annotations, bare or valued returns, fallthrough and higher-order calls. Expression and block arrows, including async arrows, capture lexical `this`. |
| Control flow | `if` and `else`, `while`, `do…while`, classic `for` with per-iteration bindings, unlabeled `break` and `continue`, `throw` and empty statements. |
| Expressions | Numbers, booleans, `null`, unescaped names and strings, `this`, grouping, arithmetic, relational and equality comparisons, ternaries, short-circuit logic, nullish coalescing, unary `+ - ! ~` and prefix or postfix updates on names. |
| Objects and calls | Dense arrays, object literals with static identifier keys and shorthand, dot and computed property reads, plain assignment to names and properties, ordinary and chained calls, and method calls preserving the receiver. |
| ES modules | Static named, default, namespace and side-effect imports. Exported bindings, aliases, re-exports, star and namespace exports, default expressions, named default functions, quoted external names and `import.meta`. |
| Async execution | `await` in async functions, async arrows and at module top level. Dynamic `import(specifier)` and `import(specifier, options)`, including JSON import attributes. |
| CommonJS | Lexical wrapper parameters, top-level `this` and `return`, `module.exports`, `require` (including synchronous ES modules) and `require.resolve`. Hashbangs preserve the original source offsets. |
| Annotations | `number`, `string`, `boolean` and `void` on parameters, returns and bindings. Return annotations also support `Promise<T>` for those four types. The annotation does not constrain incoming or returned JS values. |

The subset excludes block-level function declarations, duplicate bindings,
directives, `arguments`, `eval`, rest, default or optional parameters,
generators, general generics, spread, optional chaining, destructuring,
compound assignment, `for…in`, `for…of`, `switch` and `try`. Object literal
methods, accessors and `__proto__` keys are unsupported. String literals
cannot contain escapes. Binary operator gaps allow whitespace only.
Direct mode rejects named script arguments, forced strict mode on scripts,
legacy const-as-var and ECMAScript versions before ES2021.
Function source reflection in direct mode preserves the original TypeScript
text, including annotations.

### Selecting and loading modules

| Input | Execution |
| --- | --- |
| `.mts` or `application/typescript+module` | Strict ES module. A `.cts` source must contain top-level `await` to use the module MIME type. |
| `.ts` with static import, export or `import.meta` | Strict ES module, including when all imports are erased. |
| `.ts` or `.cts` with top-level `await` | Strict ES module, including when CommonJS is enabled. |
| `.ts` without module syntax, or `.cts` without top-level `await` | GraalJS CommonJS when the host enables `js.commonjs-require`. Otherwise script evaluation. A `.cts` source here rejects static ES imports and exports. |

The actual file path takes precedence over the display name. A source with
only a file URI and content can use the URI as its base for imports. Host
file access remains subject to Truffle I/O permissions. Entry points do
not install a process-wide loader. To get the namespace from `Context.eval`,
enable `js.esm-eval-returns-exports`. CommonJS evaluation returns
`module.exports`.

* GraalJS handles linking, evaluation, live bindings and cyclic module
  records. Oxc supplies requests and binding spans. On TypeScript input,
  unused imported values are removed using Oxc's existing semantic pass.
  A binding used only in a type or shadowed by a parameter can disappear.
  A reference captured by a function or used by a re-export keeps it alive.
  An entirely erased import skips initialization of the dependency. Use
  `import './setup.ts'` to request side effects explicitly. Empty import and
  re-export lists also request evaluation. Plain JS preserves JS semantics.
* For local paths, prefer an exact file. Try suffixes `.mts`, `.ts`, `.mjs`,
  `.js` in order, then map a missing `.js` to `.ts` or `.mts`, or a missing
  `.mjs` to `.mts`. Try directory indexes last. A trailing slash selects the
  directory. With CommonJS enabled, `.cts` and `.cjs` follow the other
  suffixes, and a missing `.cjs` can select `.cts`. Bare packages and host
  hooks stay with the GraalJS resolver. The Bun 1.5.0 comparisons cover
  local files, including precedence when multiple candidates exist.
* The frontend builds a CommonJS function in IR with the parameter order from
  `CommonJSRequireBuiltin`. GraalJS creates the module and bound require
  objects, executes the wrapper, and caches by file in the current realm.
  A failed initialization removes its partial entry from that cache. Imported
  `.cts` files use GraalJS's CommonJS bridge unless promoted by top-level
  `await`. Imported `.ts` and `.mts` files in an ES graph use module grammar.
* `import()` on its own leaves scripts and CommonJS wrappers in their
  original mode. The executing function keeps its source as the referrer,
  including after its parent returns. GraalJS runs the promise jobs and
  propagates loading and evaluation failures. The direct path honors
  `js.top-level-await` and `js.import-attributes`.
* With the standard GraalJS CommonJS loader enabled, `require()` can
  synchronously evaluate `.mts`, module `.ts` and `.mjs` files. It shares
  the live namespace with static and dynamic imports. An explicit
  `export { value as "module.exports" }` selects and caches the value
  returned by `require()`. The namespace exposes only declared exports.
  No synthetic `__esModule` marker is added.
* The loader checks static dependencies before executing any module body.
  It delays the CommonJS bridge's export discovery until this check passes.
  A graph containing top-level `await` throws `ERR_REQUIRE_ASYNC_MODULE`,
  even after a successful `import()`. This follows Elide's preflight rule.
  A cycle back into an ES module currently loading through CommonJS throws
  `ERR_REQUIRE_CYCLE_MODULE`. Pure ES and CommonJS cycles retain their
  respective GraalJS semantics. Computed calls to `require()` are checked
  when reached. Preflight cannot predict those calls.
* Direct mode still rejects static import attributes, escaped specifiers,
  anonymous default function declarations, `import.source` and `import.defer`.
  The optional frontend does not register a general TS handler for arbitrary
  JS entry points or implement Bun's full package or tsconfig resolution.

### Execution and lifetime

* Java validates the original string and passes UTF-8 in confined native memory.
  Oxc normally parses once. For ambiguous top-level `await` such as
  `await(42)`, semantic analysis distinguishes a reference to a local
  binding from an unbound name. Unbound top-level uses and failed script
  parses containing `await` can trigger one strict module retry. The
  retry must contain a real top-level await expression. Explicit module
  grammar needs no retry. Oxc checks early errors before publishing records. A bounded walk emits nested scope records and postfix
  expressions into a vector in the same bump allocator. The AST remains
  private to Rust.
* Myna generates the Rust record and Java FFM layout, offsets, and downcalls
  from `typescript.seam`. The output is a borrowed slice of 24-byte records.
  Java reads it in place. No serialized tree, intermediate JS text or per-node
  native calls are needed. The input encoding, record creation, Java IR and
  retained type nodes still allocate. Non-ASCII input also needs an offset map.
* `IRDecoder` matches headers, parameters, bodies and closing braces. Each
  statement consumes its operands. Each function has a separate expression
  stack so a nested arrow cannot consume an enclosing expression's operands.
  Closing a child scope propagates captures before its parent closes. The decoder moves function declarations to the
  front of the enclosing script or function while retaining lexical declaration
  order. The resulting tree contains no borrowed native memory.
* `DirectIR` releases the arena in a finally block before translation.
  `JavaScriptTranslator.translateParsedScript` and `translateParsedModule`
  consume the initial tree once.
  In bytecode mode all functions in one source share a root collection. If
  instrumentation later requests fresh IR, the retained callback runs Oxc on
  the original TS source. It never passes TypeScript text to the JS parser.
  The callback retains the source, without retaining the initial parser tree.

To exercise the generic engine hook, run these from the graal-js suite.

```sh
mx build --dependencies TRUFFLE_JS_TESTS,TRUFFLE_RUNTIME
mx unittest BytecodeSourceUnitTest ESModuleTest ImportWithCustomFsTest ImportAttributesWithCustomFsTest ESModuleDataURLTest ModuleNotFoundErrorTest CommonJSWithCustomFsTest CommonJSRequireTest
```

### Local parse benchmarks

```sh
TS_RELEASE=1 ./run.sh --bench false 2 600
TS_RELEASE=1 ./run.sh --bench true 64 120
```

Arguments select js.bci, declaration count and parses per batch. Each input
repeats `const xN: number = (20 + 1) * 2;` and ends with `x0`. Inputs have
caching disabled. Nine warmup rounds precede nine timed rounds with rotating
mode order. The runner reports median batch means for Context.parse and
current-thread Java allocation. It excludes execution, source creation, native
allocation and other threads. The direct path is specialized for this small
grammar. The timings include differences in translation and language dispatch.

#### Exported arrow in an ES module

```sh
TS_RELEASE=1 ./run.sh --bench-file false modules/math.mts 500
TS_RELEASE=1 ./run.sh --bench-file true modules/math.mts 500
```

Medians of three fresh JVMs per interpreter, GraalVM 25.7.0-elide.17,
fixed 512 MiB heap, optimized Rust and 500 parses per batch. The workload
parses one exported arrow and excludes graph loading, linking and execution.

| Interpreter | Strip µs | Typed µs | Direct µs | Strip bytes | Typed bytes | Direct bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| AST | 8.67 | 9.41 | 9.13 | 12,936 | 14,088 | 9,984 |
| Bytecode | 6.76 | 6.66 | 7.30 | 16,592 | 17,768 | 13,784 |

Against typed mode, direct parsing saved 29% of caller-thread Java allocation
on AST and 22% on bytecode. AST took 3% less time. Bytecode took 10% more
time, with per-JVM differences ranging from 1% faster to 16% slower. No RSS,
native allocation or instruction-count claim follows from these measurements.

#### Typed arrows, loops and property access at `d2a9b8f3a85`

```sh
TS_RELEASE=1 ./run.sh --bench-file false flow.ts 500
TS_RELEASE=1 ./run.sh --bench-file true flow.ts 500
```

The file workload accepts a script supported by all three modes. The table
uses `flow.ts`, 500 parses per batch and medians across three fresh JVMs per
interpreter on GraalVM 25.7.0-elide.17 with a fixed 512 MiB heap and optimized
Rust. Time and Java allocation are per parse. These measurements exclude
RSS, native allocation and instruction counts.

| Interpreter | Strip µs | Typed µs | Direct µs | Strip bytes | Typed bytes | Direct bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| AST | 11.15 | 11.96 | 10.75 | 26,432 | 28,176 | 22,736 |
| Bytecode | 16.60 | 17.45 | 14.44 | 30,240 | 31,984 | 26,504 |

Direct parsing took 10% less time on AST and 17% less on bytecode compared
with typed mode. Across the three JVMs the reductions ranged from 8% to 17%
on AST and 15% to 18% on bytecode. Use these as local observations.

#### Function declarations and calls at `e22ff9563f8`

```sh
TS_RELEASE=1 ./run.sh --bench-functions false 1 1000
TS_RELEASE=1 ./run.sh --bench-functions true 16 200
```

The function workload repeats a typed declaration with one parameter, one
local binding and a return expression, then ends with a call to the first
function. Each row shows the median of three fresh JVMs with a fixed 512 MiB
heap, optimized Rust and GraalVM 25.7.0-elide.17. Batches contain 1,000 parses
for one function and 200 for 16. Times are µs per parse and allocations are
bytes per parse on the Java caller thread. Compare modes within a row.

| Interpreter | Functions | Strip µs | Typed µs | Direct µs | Typed bytes | Direct bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| AST | 1 | 4.66 | 5.34 | 3.50 | 15,056 | 9,928 |
| AST | 16 | 40.41 | 46.38 | 27.52 | 120,528 | 87,696 |
| Bytecode | 1 | 5.98 | 6.69 | 4.67 | 17,208 | 12,072 |
| Bytecode | 16 | 58.32 | 64.77 | 43.53 | 132,592 | 99,608 |

The initial one-function bytecode experiment allocated about 19.8 KB per
direct parse using the standalone function translator. Sharing a source unit
between the script and its functions removed that regression. The update test
checks that instrumentation can still rebuild the original root collection.

#### Previous arithmetic measurements

Earlier arithmetic baseline at `78c1c79e612`, before the function work.
Medians across three fresh JVMs per row, GraalVM 25.7.0-elide.17,
512 MiB fixed heap, optimized Rust, 600 parses per batch for two declarations
and 120 for 64. Times are microseconds per parse. Allocation is bytes per
parse on the Java caller thread.

| Interpreter | Declarations | Strip µs | Typed µs | Direct µs | Typed bytes | Direct bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| AST | 2 | 9.11 | 24.27 | 8.61 | 12,096 | 6,784 |
| AST | 64 | 64.41 | 75.85 | 36.44 | 156,384 | 83,592 |
| Bytecode | 2 | 7.01 | 5.99 | 3.92 | 13,680 | 7,528 |
| Bytecode | 64 | 128.23 | 117.09 | 71.13 | 173,632 | 99,784 |

Use these as local observations. The two-declaration AST case ranged from
11.56 to 28.46 µs in typed mode and 5.36 to 15.85 µs in direct mode. The host
was shared with other builds. Avoid using these timings as regression thresholds.

## Strip and typed data flow

1. `TypeScriptLanguage` selects strip mode for `application/typescript` (default)
   and typed mode for `application/typescript+typed`. The file runner defaults
   to typed mode for experimentation.
2. Oxc parses the original TypeScript once and checks early errors. A visitor
   records erasure ranges
   and optionally captures nested type syntax. There is no transformer or code
   generator. The native arena expires before returning to Java.
3. The owned little-endian buffer uses 32-bit words for the module flag, edit
   count, each edit (start, end, statement flag), and type count. Each type
   carries its span, owner span, parent index (-1 for roots), and two
   length-prefixed ASCII Oxc kind names. Java converts UTF-8 byte offsets to
   half-open UTF-16 ranges, then releases the buffer. Kind names track the
   pinned Oxc version. This format is private to the paired build.
4. Java blanks erased syntax while preserving source length and line breaks.
   A semicolon keeps erased declarations from joining adjacent expressions.
   GraalJS parses the resulting JavaScript through Truffle's internal parser.
   The TS root retains the original source and type nodes. There is no
   process-wide transpilation cache.
5. `Program.hints()` selects direct number, string and boolean annotations.
   The side table records syntax only. Aliases are unresolved and assertions
   and union members produce no hints. A future consumer must check actual
   values and fall back to ordinary JS behavior. No compiler specialization
   is enabled here.

## Scope

Use small trusted inputs. The two-parser strip and typed path supports
examples with interfaces, aliases, annotations, generics, assertions and
whole type-only imports and exports. Runtime imports or exports select
module mode, as does an .mts name. A .cts name rejects runtime ESM syntax.
The file loader and CommonJS integration described above apply to direct
mode. Strip and typed modes still delegate the erased text to the JS parser.
TSX, type checking and native-image integration remain unsupported.

Strip and typed modes exclude enums, namespaces, decorators, parameter
properties and mixed type specifiers. Direct mode handles explicit inline
type specifiers but does not retain type trees for erased import and export declarations. The frontend also conservatively rejects assertions
that could turn strings into directives or an arrow expression into a block.
Some valid TypeScript will fail parsing. Erasure
around line breaks, directives and ambiguous expressions still needs broader
differential testing before relying on semantic equivalence.
