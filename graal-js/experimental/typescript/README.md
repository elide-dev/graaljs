# Experimental TypeScript frontend for GraalJS

This standalone Truffle language accepts explicit `ts` sources. The Oxc and
Myna dependencies, generated AST layouts, readers and TypeScript tests live here.
The engine exposes generic hooks for translated scripts, ES module records,
CommonJS wrappers and rebuilding parser IR on bytecode updates. The ordinary GraalJS build
has no Rust, Myna or TypeScript dependency.

## Quick cycle

Use Linux x86-64 with Haswell features, a JDK 25, mx, rustup, Python 3 and a sibling
Graal checkout at the suite pin. The frontend uses Elide's Myna 0.30.0
and [elide-tools/oxc 0.165.1](https://github.com/elide-tools/oxc/commit/45f05d2d878349733d089394a0dc902b89fa4830).
The tsconfig parser uses `oxc_resolver` 11.25.0, pinned to Elide's Rolldown integration.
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
./run.sh modules/generics.mts --entry
./run.sh modules/await.cts --entry
./run.sh modules/configured.mts --entry --tsconfig modules/tsconfig.json
```

All ten executions print 42. The functions example updates two independent
closures. The flow example sums positive values from an array of objects
using a typed arrow and a loop. The module example uses an extensionless
ES import and a CommonJS dependency. The async example checks that
`require("./math.mts")` and `await import("./math")` see one namespace,
then reads a CommonJS default export. The generics example passes a typed
result between a generic async function and an async arrow. The `.cts` example
uses `await(42)` to select ES module execution even with CommonJS enabled.

`--entry` enables host file access for dependency loading. Use it only on
trusted programs. `--inspect` prints the type tree and three numeric guard
candidates for `example.ts` without executing it. After frontend changes,
rerun just the command of interest. Cargo generates Rust ABI checks and Java
FFM bindings from [typescript.seam](typescript.seam) (ABI 9).
[generate-layout.py](generate-layout.py) uses offline Cargo metadata to find the
exact Oxc Git dependency. It reads the fork's `ast_tools` layout assertions,
enum definitions, arena vector layout and raw-transfer discriminants. A source
distribution containing only the published crates lacks those generator inputs.
The runner compiles the adapter against the local engine and enables native access for
this JVM.

```sh
./run.sh
./check.sh
NODE_TS_FIXTURES="$HOME/workspace/testsuite/suites/node/test/fixtures/typescript" ./check.sh
```

The no-argument runner tests direct IR, strip and typed modes on the AST and
bytecode interpreters. When `NODE_TS_FIXTURES` is set, the harness walks
all `.ts`, `.mts` and `.cts` files there. The current Node snapshot has
77 files. Each mode accepts 71 and returns a guest syntax error for six.
These checks parse individual files without linking or executing them.
The six cases cover invalid syntax, enums, namespaces, parameter properties,
decorators and an unpromoted `.cts` with runtime module syntax.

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

## Native toolchain

`rust-toolchain.toml` selects Elide's `nightly-2026-11-28` for the frontend
directory only. Run `rustup show active-toolchain` here to install the pinned
compiler and components on a new machine. The native library and the GraalJS
Native Image performance probe target Haswell. Rust also explicitly enables
AES, uses generic tuning and generates position-independent code.

The launchers look for `ELIDE_TOOLCHAIN_HOME_LOCAL`, `ELIDE_TOOLCHAIN_HOME`,
the pinned Elide 2026.12.5 mise install and then `elide-toolchain` on PATH.
To use an existing Elide checkout directly, set the bundle root before running
the tests.

```sh
export ELIDE_TOOLCHAIN_HOME="$HOME/workspace/labs/WHIPLASH-main/.dev/toolchains/elide-toolchain/mise"
./check.sh
```

The bundle supplies the GNU Clang driver, C++ compiler, archiver and LLD.
Rust uses the project nightly even when the bundle ships a different Rust
channel. The launcher checks the LLVM major versions before building.
Host build scripts and proc macros use Clang without the target CPU or
linker-plugin flags. `JAVA_HOME` selects the JDK for Myna, javac and execution.

`TS_RELEASE=1 ./run.sh` rebuilds the Rust standard library and lets LLD run
ThinLTO across bitcode inputs. Release settings follow Elide's on-demand
libraries with optimization level 2, one code generation unit and panic
unwinding for the FFM boundary. The GNU build keeps glibc's dispatched
memory routines. If no bundle is installed, Cargo handles standalone
ThinLTO with the system linker. When the bundle is available, `./check.sh`
checks the LLVM summaries in the actual release archives and the linker
identity in the shared library.

Oxc's parser needs syntax, spans and identifier hashes for semantic analysis.
The standalone build disables its optional regular expression AST. GraalJS
validates regex patterns after erasure. Direct mode still rejects regex
literals. The frontend uses no transformer, code generator, linter, CFG or
serialized AST. Oxc's AST crate still depends on regular expression types.

## Configure a context

Plain `ts` input uses stripping. Set `ts.mode` to `strip`, `typed` or `direct`
to choose the default for a context. A source with an explicit MIME type
always selects that frontend. Direct parsing uses the original source,
including its positions. Unsupported syntax raises a guest syntax error.

An embedder can pass an effective tsconfig document as JSONC using
`.option("ts.config", jsonc)` and `.option("ts.config-directory", directory)`.
The directory defaults to the context working directory. Alternatively, build
the immutable projection of Oxc's `TsConfig` directly.

```java
var options = new TypeScriptConfig.CompilerOptions(
    true, "./src", Map.of("@app/*", List.of("./*")), List.of(".native", ""));
var project = new TypeScriptConfig(options);
try (var context = Context.newBuilder("js", "ts")
        .option("ts.mode", "direct")
        .options(project.options("/project"))
        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
        .build()) {
    context.eval(Source.newBuilder("ts", new File("/project/main.mts")).build());
}
```

`TypeScriptConfig.parse(jsonc)` returns the same model. The host supplies
one effective configuration per context. Oxc parses comments, trailing commas
and a leading BOM without doing filesystem I/O. Resolve `extends` and project
references in the host before passing the result. The CLI reads a file only
when given `--tsconfig` with `--entry`. See [configured.mts](modules/configured.mts)
and [tsconfig.json](modules/tsconfig.json) for a runnable example.

The following settings affect direct mode. Other compiler fields have no
runtime effect. Strip and typed modes pass their erased text to GraalJS.

| Compiler option | Runtime effect |
| --- | --- |
| `verbatimModuleSyntax` | Defaults to false. Set true to keep value imports, dependency initialization and link checks even for unused bindings. Explicit type-only specifiers still disappear. |
| `baseUrl` | Base directory for bare file lookups after alias targets fail, relative to the configuration directory. Without it, alias targets use the configuration directory and unmapped names go to GraalJS. |
| `paths` | Prefer an exact match, then the longest prefix before a single wildcard. Equal prefixes follow declaration order. Try replacement paths in order. `${configDir}` can anchor a target at the project root. Use `LinkedHashMap` when order matters. |
| `moduleSuffixes` | Probe in order before each extension. `[".native", ""]` tries `file.native.mts` before `file.mts`. Omitting the empty string from a nonempty list excludes the original file. An empty list disables suffix probing. |

The same project settings apply across the frontend's graph, including
static imports, dynamic imports, `require` and `require.resolve`. There is no
per-package config discovery. File resolution uses GraalJS's Truffle filesystem,
permission checks and canonical module caches. Enabling file access in the
example is a host decision. It is unnecessary for in-memory scripts.

## Checks before extending the grammar

`./check.sh` checks Rust formatting, Clippy with warnings as errors, native
tests, layout generator tests and the Java integration suite against debug and optimized native
libraries. It also runs [Trufflecheck](TRUFFLECHECK.md) on 20 frontend and
13 engine integration files. Changes to the 51 reviewed engine diagnostics
or any new findings fail the check. The script runs locally after the mx
build. It is independent of the default JS build and CI. For rapid iteration,
`./run.sh` runs just the Java suite against one build. Test sources are separate from the runner.

| Contract | Evidence |
| --- | --- |
| Only the Rust seam handles raw pointers | Crate lint policy and Clippy require explicit, documented unsafe blocks. |
| Native and JVM bindings agree | Myna layout assertions, startup fingerprint comparison and a mismatch test. A native fixture fixes the numeric wire tags and operand order. |
| Parse views expire before their input | OxcArenaTest checks stale and wrong-thread reads, release on exceptions, bounds across chunks and detached Unicode metadata. Four JVM workers compare 400 independent parses per build. |
| AST layouts agree | The Rust build checks generated offsets, sizes, alignments and optional discriminants. A second fingerprint covers Oxc source and layout changes. Tests compare direct and compatibility translation on the same native root. |
| Record decoding checks structure | BoundaryTest injects unknown tags, partial stacks, truncated results, invalid counts, parent indices, broken scope nesting, mismatched arity and UTF-8 boundaries. |
| JS behavior agrees on the tested subset | FrontendTest compares 320 arithmetic programs with ordinary GraalJS on each interpreter, including NaN, infinity and signed zero. It also checks lexical scope, option guards, invalid syntax and source offsets. |
| Functions preserve lexical state | FunctionTest compares with a separate JS realm using eager and lazy AST translation and bytecode execution. It covers shadowing, hoisting, mutable captures, argument order, missing arguments, temporal dead zones and writes to constants. |
| Control flow and property operations preserve JS behavior | FlowTest compares 125 programs per eager AST, lazy AST and bytecode configuration. Cases include per-iteration captures, lexical `this`, short-circuit evaluation, receiver binding, evaluation order, Unicode strings and arrow name inference. It also checks thrown values, error classes and retained type spans. |
| Bytecode updates use the right parser | FunctionTest upgrades three live roots to complete instrumentation and calls the existing closure again. BytecodeSourceUnitTest exercises the generic handoff with a display source that cannot be parsed as JS. |
| Type information cannot change execution | GenericsTest compares direct metadata against Oxc typed mode and checks that erasure preserves values, arity, receivers and evaluation order. FunctionTest passes a string to a number-annotated function and checks JS concatenation. |
| Type codes agree across the seam | A Rust test compares the 62 stable names and ordinals with `IRTypeTree.Kind`. BoundaryTest injects invalid counts, parents and kinds into a generic call. |
| Module graphs preserve identity and ordering | ModuleTest compares paired JS and TS graphs, cycles, live exports, strictness, import.meta, errors, and denied I/O. ResolutionTest checks actual file paths, URI-only entries, source fallbacks, mixed JS graphs and unused imports. |
| Static attributes travel with their requests | AttributeTest checks JSON identity through imports and re-exports, duplicate keys, disabled options, invalid data, mismatched module types and erased requests. |
| CommonJS uses the realm cache | CommonJSTest checks wrapper bindings, delayed and detached resolution, top-level returns, partial exports in cycles, retries after throws and shared identity across import and require. |
| Async modules honor dependency order | AsyncModuleTest checks promise jobs, import options, syntax errors, rejected evaluations, mixed-language graphs, shared sources in independent contexts and bytecode updates. |
| Synchronous loads never start a static graph with top-level await | RequireModuleTest checks early CommonJS and ES side effects, retries after successful async import, cycles, cached errors, live namespace identity and the `__esModule` marker. |
| Settings are context-local | ConfigTest, ConfigImportTest and ConfigResolutionTest exercise JSONC, typed records, malformed buffers, shared engines and sources, suffix exclusions, aliases, JSON attributes, link errors and synchronous preflight. |
| Erased syntax keeps runtime semantics | AssertionTest, ConstructorTest, ParameterTest, FunctionExpressionTest, TemplateTest and DestructuringTest cover receivers, evaluation order, source spans, arity, recursion, string coercion and binding initialization. MixedSpecifierTest checks erasure alongside real ES module evaluation. |
| Direct mode never retries through stripping | Unsupported AST forms use the checked program for compatibility projection. Unsupported direct syntax raises a guest syntax error. |

For each new syntax form, add a positive execution comparison, an invalid
or unsupported neighbor and a source-range test. Prefer Oxc schema access
and existing GraalJS node constructors. Exercise the reader directly so
a compatibility projection cannot hide missing AST support. Update
`typescript.seam` and bump the module ABI for any change in wire meaning.
Myna fingerprints alone cannot describe how a tag is interpreted.

### Failure and ownership rules

The JVM owns the UTF-8 input in a confined arena. Myna declares the input
borrow for the entire `ParseArena` lifetime because Oxc strings may point
into it. `OxcParse` calls the raw generated binding to avoid the owning
factory's extra input copy. A successful open transfers one lease, even
when the descriptor reports a syntax diagnostic. The reader detaches
Java results, releases the lease in a finally block and closes the input
arena. Configuration parsing still transfers its own boxed byte slice.
Negative statuses indicate bridge failures. They must not be
reported as guest syntax errors. Rust catches unwinding parser panics at the
boundary. This does not protect against stack exhaustion, process aborts,
out-of-memory failures or a faulty native library returning invalid pointers.
Use trusted inputs. Direct lowering limits combined scope and expression
nesting to 128 levels. Each retained type tree has a separate depth limit
of 128 below its root in direct mode. The shared visitor bounds recursive
expression, statement, binding and type walks before the semantic pass.
These limits apply after Oxc parsing and cannot bound parser recursion.

## Direct parser path

Select `application/typescript+ir` for direct parsing. The CLI uses `--ir` for
isolated evaluation and `--entry` for file execution with GraalJS CommonJS
enabled. Unsupported syntax is a guest syntax error without a strip retry.

| Area | Direct support |
| --- | --- |
| Declarations | Named ordinary and async functions at script or function-body level, including nested and forward declarations. Single-name `const` and `let` bindings, including uninitialized `let`. Flat object patterns with identifier keys and aliases, including exported bindings. |
| Scopes | Braced blocks, shadowing, captures across multiple functions and mutable captured bindings. |
| Functions | Named and anonymous function expressions, optional positional parameters, erased `this` receivers, optional return annotations, bare or valued returns, fallthrough and higher-order calls. Expression and block arrows, including async arrows, capture lexical `this`. |
| Control flow | `if` and `else`, `while`, `do…while`, classic `for` with per-iteration bindings, unlabeled `break` and `continue`, `throw` and empty statements. |
| Expressions | Numbers, booleans, `null`, unescaped names, strings with escapes, untagged templates with up to 128 substitutions, `this`, grouping, arithmetic, relational and equality comparisons, ternaries, short-circuit logic, nullish coalescing, unary `+ - ! ~` and prefix or postfix updates on names. |
| Objects and calls | Dense arrays, object literals with static identifier keys and shorthand, dot and computed property reads, plain assignment to names and properties, ordinary and chained calls, `new` with optional type arguments, and method calls preserving the receiver. |
| ES modules | Static named, default, namespace and side-effect imports. Exported bindings, aliases, re-exports, star and namespace exports, default expressions, named default functions, quoted external names and `import.meta`. Imports and re-exports can use `with` attributes. |
| Async execution | `await` in async functions, async arrows and at module top level. Dynamic `import(specifier)` and `import(specifier, options)`, including JSON import attributes. |
| CommonJS | Lexical wrapper parameters, top-level `this` and `return`, `module.exports`, `require` (including synchronous ES modules) and `require.resolve`. Hashbangs preserve the original source offsets. |
| Generics | Type parameters on ordinary and async functions and arrows, including constraints and defaults. Explicit call type arguments, nested type applications and qualified names. Top-level type aliases and interfaces, including `export type Name = …` and `export interface Name …`. |
| Annotations | Primitive and literal types, references, arrays, tuples, unions, intersections, object and function types. Indexed access, mapped and conditional types, `infer`, type predicates and queries. Assertions with `as`, `satisfies`, `!` and angle brackets. Annotations never constrain incoming or returned JS values. |

The subset excludes block-level function declarations, duplicate bindings,
directives, `arguments`, `eval`, rest or default value parameters,
generators, spread, optional chaining, array or nested patterns,
destructured parameters, pattern defaults and patterns in loop headers,
compound assignment, `for…in`, `for…of`, `switch` and `try`. Object literal
methods, accessors and `__proto__` keys are unsupported. Tagged templates and escaped module
specifiers remain unsupported. Standalone instantiation expressions such
as `const specialized = identity<number>` and namespaces are unsupported.
Direct mode rejects named script arguments, forced strict mode on scripts,
legacy const-as-var and ECMAScript versions before ES2021.
Function source reflection in direct mode preserves the original TypeScript
text, including annotations.

### Erasure and retained type information

In [modules/generics.mts](modules/generics.mts), `read<number>(load<number>(42))`
calls each function with one value argument. Type arguments disappear before
execution. The interface and type alias add no JS bindings or module exports.

`DirectIR.parse(source).types()` retains the erased syntax as a preorder list
of `TypeScript.TypeNode` records. Each node carries the Oxc kind, original span,
owner kind and span, and parent index in that list. Spans are half-open UTF-16
offsets into the original source. A root's parent is `-1`. This preserves the
difference between a direct `: number` annotation and a nested type argument
such as `Promise<number>`. Aliases remain unresolved. The compiler does
not specialize code based on these records.

Direct mode erases whole type-only imports and export lists, including
`export type * from './types'`, without retaining their type trees. Typed
mode records those declarations. Direct mode also accepts mixed lists such
as `import { type T, make } from './factory'` and removes the type specifiers.
Strip and typed modes also erase inline type specifiers in mixed import and export lists.

### Selecting and loading modules

| Input | Execution |
| --- | --- |
| `.mts` or `application/typescript+module` | Strict ES module. A `.cts` source must contain top-level `await` to use the module MIME type. |
| `.ts` with static import, export or `import.meta` | Strict ES module, including when all imports are erased. |
| `.ts` or `.cts` with top-level `await` | Strict ES module, including when CommonJS is enabled. |
| `.ts` without module syntax, or `.cts` without top-level `await` | GraalJS CommonJS when the host enables `js.commonjs-require`. Otherwise script evaluation. A `.cts` source here permits erased type-only declarations and rejects runtime static ES imports and exports. |

The actual file path takes precedence over the display name. A source with
only a file URI and content can use the URI as its base for imports. Host
file access remains subject to Truffle I/O permissions. Entry points do
not install a process-wide loader. To get the namespace from `Context.eval`,
enable `js.esm-eval-returns-exports`. CommonJS evaluation returns
`module.exports`.

* GraalJS handles linking, evaluation, live bindings and cyclic module
  records. Oxc supplies requests and binding spans. On TypeScript input,
  unused imported values are removed by default using Oxc's existing semantic pass.
  A binding used only in a type or shadowed by a parameter can disappear.
  A reference captured by a function or used by a re-export keeps it alive.
  An entirely erased import skips initialization of the dependency. Use
  `import './setup.ts'` to request side effects explicitly. Empty import and
  re-export lists also request evaluation. Plain JS preserves JS semantics.
* Use `import data from './data.json' with { type: 'json' }` or
  `export { default as data } from './data.json' with { type: 'json' }`
  with `js.import-attributes` and `js.json-modules` enabled. Keys may be
  identifiers or quoted strings. Values must be strings. Duplicate keys,
  escapes and the older `assert` form are rejected. An unused value import
  still checks the attributes option even when it issues no load. Explicit
  type-only requests disappear before that check.
* For local paths, prefer an exact file. Try suffixes `.mts`, `.ts`, `.mjs`,
  `.js` in order, then map a missing `.js` to `.ts` or `.mts`, or a missing
  `.mjs` to `.mts`. Try directory indexes last. A trailing slash selects the
  directory. With CommonJS enabled, `.cts` and `.cjs` follow the other
  suffixes, and a missing `.cjs` can select `.cts`. Unmapped packages and host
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
  returned by `require()`.
* After a successful `require()` of an ES module, `ns.__esModule` reads as
  `true` and `'__esModule' in ns` succeeds on the shared namespace, even
  for references obtained by an earlier import. The synthetic marker has
  no own property descriptor and is absent from `Reflect.ownKeys(ns)` and
  `Object.keys(ns)`. An explicit `__esModule` export keeps its value and
  ordinary export behavior. An import alone or a failed synchronous load
  leaves the namespace unmarked.
* The loader checks static dependencies before executing any module body.
  It delays the CommonJS bridge's export discovery until this check passes.
  A graph containing top-level `await` throws `ERR_REQUIRE_ASYNC_MODULE`,
  even after a successful `import()`. This follows Elide's preflight rule.
  A cycle back into an ES module currently loading through CommonJS throws
  `ERR_REQUIRE_CYCLE_MODULE`. Pure ES and CommonJS cycles retain their
  respective GraalJS semantics. Computed calls to `require()` are checked
  when reached. Preflight cannot predict those calls.
* Direct mode still rejects escaped specifiers,
  anonymous default function declarations, `import.source` and `import.defer`.
  The optional frontend does not register a general TS handler for arbitrary
  JS entry points or implement Bun's full package or tsconfig resolution.

### Execution and lifetime

* Java validates the original string and passes UTF-8 in confined native
  memory. Oxc normally parses once. For an input containing `await`, direct
  mode tries module grammar first so an unbound top-level `await(42)` parses
  as an await expression. A nested await, property name or comment alone
  cannot promote a script. When there is no module syntax, the frontend can
  discard the provisional module header and check the same tree as a script.
  Only forced scripts and provisional await probes request Oxc's optional
  module record. Ordinary imports use the existing binding records.
  A script binding named `await` or a CommonJS top-level return can require
  one retry under the original grammar. Forced modules need no retry.
* For ordinary scripts, `OxcScript` reads Oxc's arena-allocated `Program`
  using generated offsets and discriminants. It builds GraalJS nodes for
  lexical bindings, named functions and closures, returns, calls, properties,
  arrays, objects, arithmetic and assertions. The shared Oxc visitor collects
  type facts without generating edits. These scripts also support `typeof`,
  `void`, bitwise and shift operators, exponentiation, `in`, `instanceof`,
  comments between operands and erased types such as `import('./types').T`.
  These additions currently require the entire script to use the AST reader.
* A parse snapshots Oxc's used memory ranges after allocating the root and
  facts. `SegmentOxcMemory` maps one read-only FFM segment per chunk and
  checks vector extents. The single-chunk path uses FFM's own bounds and
  alignment checks. No reader creates a Java mirror of the Oxc tree or
  makes a native call per node. The paired build targets little-endian
  Linux x86-64. Rust verifies layouts at compile time and Java checks the
  Myna ABI at startup and the Oxc layout ID before following any AST pointer.
* Modules, CommonJS, provisional await parses and top-level control flow
  still use the scoped 24-byte record decoder. Other uncovered forms,
  including arrows, can request this projection once from the same checked
  script. A failed AST memory check or guest error propagates immediately.
  This compatibility path retains compact primitive annotations and
  `IRTypeTree` validation for richer types.
* `IRDecoder` matches headers, parameters, bodies and closing braces. Each
  statement consumes its operands. Each function has a separate expression
  stack so a nested arrow cannot consume an enclosing expression's operands.
  Closing a child scope propagates captures before its parent closes. The decoder moves function declarations to the
  front of the enclosing script or function while retaining lexical declaration
  order. The resulting tree contains no borrowed native memory.
* `OxcParse` releases the arena in a finally block before translation.
  `JavaScriptTranslator.translateParsedScript` and `translateParsedModule`
  consume the initial tree once.
  In bytecode mode all functions in one source share a root collection. If
  instrumentation later requests fresh IR, the retained callback runs Oxc on
  the original TS source. It never passes TypeScript text to the JS parser.
  The callback retains the source and value-import policy. It releases the initial parser tree.

To exercise the generic engine hook, run these from the graal-js suite.

```sh
mx build --dependencies TRUFFLE_JS_TESTS,TRUFFLE_RUNTIME
mx unittest BytecodeSourceUnitTest ESModuleTest ImportWithCustomFsTest ImportAttributesWithCustomFsTest ESModuleDataURLTest ModuleNotFoundErrorTest CommonJSWithCustomFsTest CommonJSRequireTest ImportParserTest com.oracle.truffle.js.test.ModuleTest
```

### Local parse benchmarks

See the [benchmark guide](bench/README.md) for the profiling workflow.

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

#### Shared Oxc arena and type facts

Comparison against `9dd4529edf8` with identical GraalJS JARs, GraalVM
25.7.0-dev, Haswell and ThinLTO. Each cell compares median results from
three rotating fresh JVMs per variant, 2,000 uncached AST interpreter
parses per batch. [The probe](bench/README.md) counts user instructions
separately from elapsed time. RSS is the peak of the entire JVM. Allocation
covers only Java allocations on the parsing thread. All deltas are new
minus old, so negative values indicate savings.

| Input | Mode | Instructions per parse | Time (µs) | Peak RSS Δ (MiB) | Java bytes Δ per parse |
| --- | --- | ---: | ---: | ---: | ---: |
| `direct.ts` | strip | 143,059 → 140,673 | 10.23 → 9.80 | -0.48 | -26 |
| `functions.ts` | strip | 375,434 → 373,005 | 24.74 → 25.94 | -0.39 | -72 |
| `flow.ts` | strip | 459,625 → 457,869 | 31.17 → 31.59 | +0.21 | -50 |
| `direct.ts` | typed | 164,459 → 149,111 | 11.10 → 10.95 | -0.27 | -756 |
| `functions.ts` | typed | 409,146 → 379,302 | 28.04 → 25.36 | +0.23 | -1,503 |
| `flow.ts` | typed | 484,581 → 462,937 | 33.90 → 35.64 | -0.23 | -1,162 |
| `direct.ts` | direct | 111,755 → 119,919 | 7.39 → 9.27 | +0.77 | +155 |
| `functions.ts` | direct | 294,737 → 312,315 | 19.33 → 20.24 | -0.22 | -104 |
| `flow.ts` | direct | 365,187 → 366,545 | 23.66 → 24.12 | +0.62 | +63 |

Typed mode removes per-fact kind strings and reduces instructions and
allocation on all three inputs. Plain stripping shows smaller savings.
The AST reader eliminates the scoped record projection for `direct.ts`
and `functions.ts`, but the JVM still spends more instructions traversing
the checked arena on these small inputs. `flow.ts` uses the compatibility
decoder for the top-level loop. Timings varied between trials and the peak
RSS changes were below one MiB. These results do not measure Native Image
execution or suggest changing the default mode.

#### Oxc and toolchain update

These numbers compare the first ABI 8 build (`46845f69fcc`, Oxc 0.163.0,
standalone Cargo release) to Oxc 0.165.1 with Elide's November 28 Rust
nightly, Haswell and the 2026.12.5 ThinLTO toolchain. The GraalJS language
JAR was identical. This is a combined change, including parser options and
the module-record fast path. It cannot attribute savings to a particular flag.

Medians of five alternating fresh JVMs per build, 2,500 uncached direct
parses per batch, AST interpreter, GraalVM 25.7.0-elide.17. These inputs
measure parsing only. They do not load dependencies or execute the program.
The configured example uses its source text without the project options.

| Input | Instructions per parse before → after | Time per parse before → after | JVM peak MiB before → after |
| --- | ---: | ---: | ---: |
| `flow.ts` | 368,661 → 364,125 | 26.15 → 25.42 µs | 139.18 → 138.88 |
| `modules/async.mts` | 377,034 → 372,983 | 26.05 → 24.70 µs | 138.90 → 138.73 |
| `modules/generics.mts` | 416,710 → 410,190 | 28.56 → 27.31 µs | 138.76 → 138.28 |
| `modules/configured.mts` | 237,350 → 233,241 | 15.75 → 15.30 µs | 138.33 → 137.75 |

The release shared object went from 2,748,408 to 1,671,600 bytes, including
symbol stripping. All peak RSS differences were under 0.6 MiB and should be
treated as noise. See the benchmark guide for snapshot creation.

```sh
taskset -c 6,8,10,12 ./bench/parse.py flow.ts modules/async.mts modules/generics.mts modules/configured.mts \
    --modes direct --rounds 5 --batch 2500 --base "$base" --json "$MX_ALT_OUTPUT_ROOT/ts-oxc165-lto.json"
```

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
2. Both modes share the Oxc parser setup and early-error checks with the
   direct frontend. Each selects its own grammar goal. The shared visitor
   records erasure ranges and optionally captures nested type syntax.
3. Myna exposes counted, arena-backed arrays of 12-byte edits and 28-byte
   type facts. A fact holds the two spans, parent index and two numeric
   Oxc `AstType` IDs. Java resolves kind names from the generated table and
   converts UTF-8 offsets to half-open UTF-16 ranges. Strip mode skips facts.
   Neither mode serializes the tree, copies kind names or calls a transformer.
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
whole and mixed type-only imports and exports. Runtime imports or exports select
module mode, as does an .mts name. A .cts name rejects runtime ESM syntax.
The file loader and CommonJS integration described above apply to direct
mode. Strip and typed modes still delegate the erased text to the JS parser.
TSX, type checking and full GraalJS Native Image integration remain unsupported.

Strip and typed modes exclude enums, namespaces, decorators, parameter
properties and TSX. See [erasure and retained type
information](#erasure-and-retained-type-information) for differences in
type-only module declarations. Strip and typed modes also conservatively
reject assertions that could turn strings into directives or an arrow
expression into a block.
Some valid TypeScript will fail parsing. Erasure
around line breaks, directives and ambiguous expressions still needs broader
differential testing before relying on semantic equivalence.

### Native Image reader check

With a GraalVM JDK 25.7 selected via `JAVA_HOME`, run
`TS_RELEASE=1 ./run.sh --svm-check` to compile and run the standalone
[Native Image reader](svm/SvmOxcMemory.java) with Haswell instructions.
It pins UTF-8 input through release, checks the same descriptor and follows
the root, binding, type and numeric literal via direct word loads. It also
checks typed and strip projections and rejects an expired borrow. The
smoke test links the Rust shared library and excludes the GraalJS engine.
