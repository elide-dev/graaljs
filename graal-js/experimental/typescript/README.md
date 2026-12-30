# TypeScript frontend for GraalJS

Add `org.graalvm.js:js-typescript` alongside the matching GraalJS runtime to
register the `ts` Truffle language. This optional JAR contains the Oxc AST reader,
the Java bindings, module support and file detector. The ordinary JavaScript
artifact remains independent. The Java build uses JDK 25 and needs neither Cargo
nor Myna. The native parser is supplied by the host and loaded on first use.

## Embedding

Use the same revision for the frontend, GraalJS and the Rust crate. Remove any
existing `ts` language registration. Hosts with their own JavaScript module loader
should install their import metadata and module delegation hooks when setting up
JavaScript so that JS entries, dynamic imports and `require` share a module map.

From the `graal-js` suite directory, build and check the JAR without a native parser.

```sh
mx build --dependencies GRAALJS_TYPESCRIPT,TRUFFLE_RUNTIME
./experimental/typescript/package-test.sh
```

Entry parsing, TypeScript imports and CommonJS report guest `SyntaxError`
objects. A located diagnostic normally shows the file, one-based line,
zero-based column, source line and caret. With `js.v8-compat` the message
contains only the parser detail. Use `PolyglotException.getSourceLocation()`
for the original source section and its one-based line and column in either
mode. The standalone analysis API reports `TypeScript.AnalysisException`
without creating a realm.

For the JVM, load a host library that exports the seam via `System.load` in the
same class loader before parsing, or put `libgraaljs_typescript.so` on
`java.library.path`. Enable native access for `org.graalvm.js.typescript` on
the module path or `ALL-UNNAMED` on the class path. Pass a host library path
to `package-test.sh` to exercise both. The frontend verifies the ABI before
it passes source data across the boundary.

For the Linux x86-64 GNU native build, use the Rust toolchain pinned in this
directory. A host crate can import the parser directly with a path dependency.

```toml
[dependencies]
graaljs-typescript = { path = "../graaljs/graal-js/experimental/typescript" }
```

Build the JARs and native crate from the same GraalJS revision. ABI 13
changes the binary result of `graaljs_ts_config`. Rebuild the native host
and the Native Image companion when moving from ABI 12. The startup
fingerprint check rejects mismatched libraries before parsing.

For Elide, wait for the matching GraalJS tag and Maven artifacts. Update
`graalvm.js` in `tools/deps.yaml` and run `tools/scripts/vendor-graaljs-typescript.mts`
at that version in the same change. Keep the generated Native Image snapshot
class with the rest of the vendored bindings. Verify the JVM and Native Image
paths before shipping the host.

If the host also uses Oxc for tooling, build both in one Cargo graph. Match
the Git URL and exact `rev` in [Cargo.toml](Cargo.toml) across the host's
Oxc dependencies and any workspace `[patch.crates-io]` entries. Cargo combines
the requested features for each shared target dependency. The frontend can
keep its minimal parser features even when the host enables code generation.
Check `cargo tree --locked -e normal -i oxc_parser` with the host's target and
features enabled. Both paths should reach one package. Link that host library
once and omit a separate parser library.

Include `extern crate graaljs_typescript as _;` in the host library to retain the
exported C functions. The checked-in Rust bindings and layout assertions support
dependency builds without running Java, Python or nested Cargo. The embedding
workspace controls its own release profile and linker. For a Native Image host,
use the matching GraalVM SDK to build the Myna bridge from this checkout.

```sh
# From graal-js, using the same classpath as the host application
./experimental/typescript/svm/bridge.sh "$HOST_CLASSPATH" js-typescript-svm.jar
```

Add the bridge JAR to the image classpath and pass the following options to
`native-image`, linking the archive once with the rest of the host.

```sh
'--features=com.oracle.truffle.js.typescript.OxcImage$Register' \
'--initialize-at-run-time=com.oracle.truffle.js.typescript.TypeScript$Native' \
-H:NativeLinkerOption=/absolute/path/to/libhost.a
```

To run the full guest probe with the host archive, set `TS_HOST_ARCHIVE` to
its absolute path and run `./svm/guest.sh` from this directory. The script also
supports a standalone shared library when no archive is supplied.

## Pre-initialize the realm and internal sources

Register the hook before Truffle initializes any contexts. In a Native Image
feature, use a method reference to a class available at runtime. An inline
lambda declared inside the feature can make the hosted-only `Feature` class
reachable from the image heap. See [PreinitGuest](svm/guest/PreinitGuest.java).

```java
public final class Install implements Feature {
    @Override
    public void afterRegistration(AfterRegistrationAccess access) {
        JSEngine.setRealmInitializedHook(Bootstrap::initialize);
    }
}

final class Bootstrap {
    static void initialize(JSRealm realm) {
        if (realm.getEnv().isPreInitialization()) {
            installGlobals(realm);
            realm.getEnv().parsePublic(internalSource);
        }
    }
}
```

Keep a strong reference to internal sources whose cached targets must
survive until first use. Use the realm's embedder data slot or an existing
host object attached to the realm. The probe retains an internal source and
checks call target identity after patching before it runs the source.

The callback runs on the entered context thread once per new top-level JS
realm, including when `ts` initializes its JS dependency. A failed callback
aborts initialization. Child realms and adoption of a baked context skip the
callback. Install only image-safe state and bind process resources at runtime.
The hook is process-wide. Pass `null` to remove it. An embedder using an
explicit module path needs access to `org.graalvm.js/com.oracle.truffle.js.runtime`.

Set `-Dpolyglot.image-build-time.PreinitializeContexts=js,ts,regex` for a mixed
image. Pre-initializing the languages alone requires no builder-side Oxc
library. To parse TypeScript in the builder, also load a matching host shared
library with `System.load` in the feature or provide `libgraaljs_typescript.so`
on the builder JVM library path. The runtime can still link a static archive.
Use `-Dpolyglot.image-build-time.PreinitializeSources=ts:/absolute/path/view.tsx`
to cache an embedder source. Match its name, content and source options at
runtime. Internal JS sources can use the realm's parser in the callback.

The builder releases Oxc arenas after each parse. Adoption installs the new
Truffle environment, project paths and an empty workspace. A context with
pre-parsed TS code requires matching TS options. Incompatible options force a
fresh context. Pre-initialization prepares function call targets, including
nested module functions, without evaluating the module graph. Guest machine
code specialization still happens at runtime.

Run the end-to-end check from this directory with a host archive and a
builder library. The check launches the resulting binary separately for JS
and TS entries and verifies source cache reuse and Tier 2 compilation.

```sh
TS_HOST_ARCHIVE=/absolute/path/libhost.a TS_PREINIT_LIBRARY=/absolute/path/libhost.so ./svm/guest.sh
```

## Quick cycle

Use Linux x86-64 with Haswell features, a JDK 25, mx, rustup, Python 3 and a sibling
Graal checkout at the suite pin. The frontend uses [Myna 0.31.0](https://github.com/elide-dev/myna/commit/976b049acd8d6cf4455ba26c37de65c3072d3ee2)
and [elide-tools/oxc 0.165.1](https://github.com/elide-tools/oxc/commit/07d542310e4275517b47d8117343a5b052ec76a8).
The standalone lockfile selects `oxc_resolver` 11.25.1. The manifest accepts
the same compatible versions as Elide's Rolldown integration.
Set MYNA_JAR to the absolute path of the generator from Elide's toolchain.
From the graal-js suite directory run the following.

```sh
export MX_ALT_OUTPUT_ROOT=/build/caches/mx/graaljs/ts-spike
export CARGO_TARGET_DIR=/build/caches/cargo/graaljs-ts
mx build --dependencies GRAALJS_TYPESCRIPT,TRUFFLE_RUNTIME
cd experimental/typescript
./run.sh example.ts --strip
./run.sh example.ts --typed
./run.sh example.ts --inspect
./run.sh arithmetic.ts
./run.sh functions.ts
./run.sh flow.ts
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
rerun just the command of interest. Standalone builds compare all committed
binding files against freshly generated output. To update them after a seam or
Oxc upgrade, run `GRAALJS_TS_GENERATE=update ./run.sh example.ts`, review the
changes and run `./check.sh`. Cargo generates Rust ABI checks and Java
FFM and Native Image bindings from [typescript.seam](typescript.seam) (ABI 13).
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

The no-argument runner tests Oxc AST execution, strip and typed erasure on the AST and
bytecode interpreters. When `NODE_TS_FIXTURES` is set, the harness walks
all `.ts`, `.mts` and `.cts` files there. The current Node snapshot has
77 files. The AST reader accepts 75. The two expected syntax errors cover
invalid input and an unpromoted `.cts` with runtime ES module syntax.
Strip and typed accept 71. Their four additional rejections cover enums,
namespaces, parameter properties and decorators. The checks parse individual
files without linking or executing them.

For additional local coverage, pass a newline-separated list of UTF-8 paths
to `./run.sh --corpus`. The runner uses the CommonJS-capable entry grammar
and the dedicated declaration parser for `.d.ts`, `.d.mts` and `.d.cts`.
It reports accepted counts by extension, prints each rejection and fails on
any rejection or an empty list. This does not test linking or execution.

Add `--translate` to eagerly translate every executable input in four
contexts, covering AST and bytecode with `ts.type-hints` both off and on.
Use `--reject` on a separate list of invalid files. Each executable input
must produce a guest syntax error under all four settings. Internal errors
fail the run. Declaration files use Oxc's declaration grammar once in either
mode. The translation checks enable CommonJS and host file access. Use
trusted local corpora.

```sh
find /path/to/sources -type f \
  \( -name '*.ts' -o -name '*.mts' -o -name '*.cts' -o -name '*.tsx' \) \
  -print | TS_RELEASE=1 ./run.sh --corpus
TS_RELEASE=1 ./run.sh --corpus --translate < valid-files.txt
TS_RELEASE=1 ./run.sh --corpus --reject < invalid-files.txt
```

The Oxc fork at `07d5423` includes focused grammar fixtures under
`tasks/coverage/misc`. The four configurations reject all 207 TypeScript
files in `fail`. Of the 102 files in `pass`, 96 are supported. Four use
legacy parameter decorators. The remaining two exercise a generic named
`await` in strict TSX (`jsx-await-yield-extends-attribute.tsx`) and 130 nested
type arguments (`type-argument-speculation.tsx`), which exceeds the retained
type depth limit. These counts cover parsing and translation only.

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
identity in the shared library. The same check verifies the Myna transition
policy and inspects the optimized Haswell leaf functions for calls, loops
and jumps outside their bodies.

Oxc's parser needs syntax, spans and identifier hashes for semantic analysis.
The standalone build disables its optional regular expression AST. GraalJS
validates the pattern and flags of regex literals under the current context's
parser options before translation. The frontend uses no transformer, code generator, linter, CFG or
serialized AST. Oxc's AST crate still depends on regular expression types.

## Configure a context

Use `application/typescript` or `text/typescript` for Oxc parsing with the original source positions.
The CLI uses this MIME type by default. `application/typescript+module`
forces module grammar. These entry points read Oxc's AST once and report
unsupported syntax as a guest syntax error. There is no erasure retry.

File detection maps `.ts` and `.cts` to `application/typescript`, `.mts` to
`application/typescript+module`, `.tsx` to `application/typescript+tsx`, and
`.jsx` to `application/javascript+jsx`. Both JSX MIME types enable JSX grammar
for in-memory sources as well.

When building a source explicitly, use language `ts` for all five extensions.
In particular, pass `application/typescript` for a CommonJS `.cts` entry
and enable `js.commonjs-require`. A `.jsx` entry needs `application/javascript+jsx`
with `ts` so the JSX parser runs before GraalJS executes the module.

Plain `ts` input with no MIME type defaults to `ts.mode=auto`. Both
`Context.eval("ts", code)` and guest `Polyglot.eval("ts", code)` use the full
Oxc grammar, including runtime enums. Requests with named script arguments
still use erasure and the JS parser. To keep the previous erasure default
for plain inputs, select `ts.mode=strip`. Use `ts.mode=typed` to retain type
information during erasure. A `.tsx` or `.jsx` filename selects JSX grammar
and a strict module unless the caller requests an erasure MIME type.
Explicit MIME types take precedence. To migrate an embedder,
remove `ts.mode=direct` and replace `application/typescript+ir` with
`application/typescript`. Code that used the latter for explicit erasure
can request `application/typescript+strip`.

An embedder can pass an effective tsconfig document as JSONC using
`.option("ts.config", jsonc)` and `.option("ts.config-directory", directory)`.
The directory defaults to the context working directory. Alternatively, build
the immutable projection of Oxc's `TsConfig` directly.

```java
var options = new TypeScriptConfig.CompilerOptions(
    true, "./src", Map.of("@app/*", List.of("./*")), List.of(".native", ""), "preact");
var project = new TypeScriptConfig(options);
try (var context = Context.newBuilder("js", "ts")
        .options(project.options("/project"))
        .allowIO(IOAccess.newBuilder().allowHostFileAccess(true).build())
        .build()) {
    context.eval(Source.newBuilder("ts", new File("/project/main.mts"))
        .mimeType("application/typescript").build());
}
```

`TypeScriptConfig.parse(jsonc)` returns the same model. The host supplies
one effective configuration per context. Oxc parses comments, trailing commas
and a leading BOM without doing filesystem I/O. Resolve `extends` and project
references in the host before passing the result. The CLI reads a file only
when given `--tsconfig` with `--entry`. See [configured.mts](modules/configured.mts)
and [tsconfig.json](modules/tsconfig.json) for a runnable example.

The following settings apply to Oxc module loading. Other compiler fields have no
runtime effect. Strip and typed modes pass their erased text to GraalJS.

| Compiler option | Runtime effect |
| --- | --- |
| `verbatimModuleSyntax` | Defaults to false. Set true to keep value imports, dependency initialization and link checks even for unused bindings. Explicit type-only specifiers still disappear. |
| `baseUrl` | Base directory for bare file lookups after alias targets fail, relative to the configuration directory. Without it, alias targets use the configuration directory and unmapped names go to GraalJS. |
| `paths` | Prefer an exact match, then the longest prefix before a single wildcard. Equal prefixes follow declaration order. Try replacement paths in order. `${configDir}` can anchor a target at the project root. Use `LinkedHashMap` when order matters. |
| `jsxImportSource` | Package or path for the automatic JSX runtime. Defaults to `react`, including with the four-argument `CompilerOptions` constructor. |
| `moduleSuffixes` | Probe in order before each extension. `[".native", ""]` tries `file.native.mts` before `file.mts`. Omitting the empty string from a nonempty list excludes the original file. An empty list disables suffix probing. |

The same project settings apply across the frontend's graph, including
static imports, dynamic imports, `require` and `require.resolve`. There is no
per-package config discovery. File resolution uses GraalJS's Truffle filesystem,
permission checks and canonical module caches. Enabling file access in the
example is a host decision. It is unnecessary for in-memory scripts.

## Checks before extending the grammar

`./check.sh` checks Rust formatting, Clippy with warnings as errors, native
tests, layout generator tests and the Java integration suite against debug and optimized native
libraries. The optimized run repeats the frontend suite with type hints
enabled. Use `TS_RELEASE=1 TS_CHECK_HINTS=1 ./run.sh` to repeat both settings
without rebuilding the debug library. `./check.sh` also runs
[Trufflecheck and NullAway](TRUFFLECHECK.md) as errors. Every Java package uses JSpecify non-null defaults.
The frontend check covers the parser, engine and TypeScript adapter. Run
`./trufflecheck.py --build` to include tests, benchmarks and tools. For rapid
iteration, `./run.sh` runs just the Java suite against one build.

| Contract | Evidence |
| --- | --- |
| Only the Rust seam handles raw pointers | Crate lint policy and Clippy require explicit, documented unsafe blocks. |
| Native and JVM bindings agree | Myna layout assertions, startup fingerprint comparison and a mismatch test. The Native Image smoke checks the same ABI through Myna’s C bindings. |
| Parse views expire before their input | OxcArenaTest checks stale and wrong-thread reads, release on exceptions, bounds across chunks and detached Unicode metadata. Four JVM workers compare 400 independent parses per build. |
| Interning preserves spelling | OxcNamesTest forces hash collisions, Unicode distinctions, evictions and workspace reuse. TemplateTest invokes a closure holding literals from an earlier parse after the arena has been recycled. |
| AST layouts agree | The Rust build checks generated offsets, sizes, alignments and optional discriminants. A second fingerprint covers Oxc source and layout changes. Layout tests perturb the Oxc schema, including the vector, Ident and JSStr representations. |
| Borrowed data is bounded | OxcArenaTest checks invalid roots, out-of-range pointers, overflowing vectors, invalid WTF-8 and expired views. BoundaryTest checks truncated edits, bad spans, owner mismatches and parent indices. |
| JS behavior agrees on the tested subset | FrontendTest compares 320 arithmetic programs with ordinary GraalJS on each interpreter, including NaN, infinity and signed zero. It also checks lexical scope, option guards, invalid syntax and source offsets. |
| Functions preserve lexical state | FunctionTest compares with a separate JS realm using eager and lazy AST translation and bytecode execution. It covers shadowing, hoisting, mutable captures, argument order, missing arguments, temporal dead zones and writes to constants. |
| Control flow and property operations preserve JS behavior | FlowTest compares 163 programs per eager AST, lazy AST and bytecode configuration. Cases include per-iteration captures, lexical `this`, short-circuit evaluation, receiver binding, evaluation order, Unicode strings and arrow name inference. It also checks thrown values, error classes and retained type spans. |
| Bytecode updates use the right parser | FunctionTest upgrades three live roots to complete instrumentation and calls the existing closure again. BytecodeSourceUnitTest exercises the generic handoff with a display source that cannot be parsed as JS. |
| Type information cannot change execution | GenericsTest compares detached metadata against typed erasure and checks that erasure preserves values, arity, receivers and evaluation order. FunctionTest passes a string to a number-annotated function and checks JS concatenation. |
| Primitive annotations are optional and guarded | TypeHintTest and ValueHintTest count guards, check isolation and reparse bytecode with instrumentation. RuntimeTest checks mismatches and side effects after Tier 2 compilation. |
| Decorator metadata belongs to one class evaluation | DecoratorMetadataTest checks inheritance across JS and TS, replacement constructors, initializer order and reentrant evaluations. |
| Type codes agree across the seam | Both paths use the generated Oxc AstType table. Rust asserts the discriminants and Java validates every ID before the lease expires. |
| Module graphs preserve identity and ordering | ModuleTest compares paired JS and TS graphs, cycles, live exports, strictness, import.meta, errors, and denied I/O. ResolutionTest checks actual file paths, URI-only entries, source fallbacks, mixed JS graphs and unused imports. |
| Static attributes travel with their requests | AttributeTest checks JSON identity through imports and re-exports, duplicate keys, disabled options, invalid data, mismatched module types and erased requests. |
| CommonJS uses the realm cache | CommonJSTest checks wrapper bindings, delayed and detached resolution, top-level returns, partial exports in cycles, retries after throws and shared identity across import and require. |
| Async modules honor dependency order | AsyncModuleTest checks promise jobs, import options, syntax errors, rejected evaluations, mixed-language graphs, shared sources in independent contexts and bytecode updates. |
| Synchronous loads never start a static graph with top-level await | RequireModuleTest checks early CommonJS and ES side effects, retries after successful async import, cycles, cached errors, live namespace identity and the `__esModule` marker. |
| Settings are context-local | ConfigTest, ConfigImportTest and ConfigResolutionTest exercise JSONC, typed records, malformed buffers, shared engines and sources, suffix exclusions, aliases, JSON attributes, link errors and synchronous preflight. |
| Erased syntax keeps runtime semantics | AssertionTest, ConstructorTest, ParameterTest, FunctionExpressionTest, TemplateTest and DestructuringTest cover receivers, evaluation order, source spans, arity, recursion, string coercion and binding initialization. MixedSpecifierTest checks erasure alongside real ES module evaluation. |
| Runtime TypeScript declarations | ClassTest, EnumTest, NamespaceTest and AliasTest exercise declaration order, private names, inheritance, merges, shadowing, alias elision and CommonJS identity. |
| Declaration metadata | DeclarationTest checks source offsets, detached signatures, overloads and ambient erasure. TypeExportTest verifies that type-only names never create runtime exports. |
| JSX evaluation | JsxTest uses a local runtime and a Bun comparison to check imports, keys, spread, children, namespaces, entities and scope. |
| No parser fallback | ConfigTest verifies that an unsupported import phase produces a syntax error on the AST path. |

For each new syntax form, add a positive execution comparison, an invalid
or unsupported neighbor and a source-range test. Prefer Oxc schema access
and existing GraalJS node constructors. Update
`typescript.seam` and bump the module ABI for any change in wire meaning.
Myna fingerprints alone cannot describe how a tag is interpreted.

### Failure and ownership rules

The host owns the UTF-8 input in a confined arena. Myna declares the input
borrow for the entire `ParseArena` lifetime because Oxc strings may point
into it. `OxcParse` calls the raw generated binding to avoid the owning
factory's extra input copy. A successful open transfers one lease, even
when the descriptor reports a syntax diagnostic. The reader detaches
the GraalJS tree and type facts, ends the lease in a finally block, then
closes the input arena.

Configuration parsing uses Myna's versioned `TsConfig` snapshot. The Rust
writer interns UTF-8 strings and preserves the order of path patterns,
replacement lists and module suffixes. Rust copies the frozen frame into
the owned byte slice used by the existing `free` entry point. The JVM
borrows that allocation through a scoped `MemorySegment`. Native Image
reads it through a generated `Pointer` view. Both validate the layout
fingerprint, row references and UTF-8 before constructing immutable Java
options. No cursor survives the call to `free`. Errors still return a UTF-8
diagnostic. The Oxc AST is never serialized into this snapshot.

Each Truffle context can retain one idle Oxc bump arena with at most 64 KiB
of chunk capacity. A normal parse makes one transitioning Myna call to
`open`. It consumes the idle workspace, resets the allocator and checks the
new program. The separate `park` leaf ends the borrow by transferring the
storage back to the context. Only idle storage can change threads. Nested
parses get independent leases. A full cache, native diagnostic, oversized
arena or standalone read leads to a normal destructor call. Context disposal
frees the idle workspace. No native owner is captured by a guest call target.

The fixed-size ABI comparison and the ownership handoff use critical FFM
calls on the JVM and no-transition imports in Native Image. Oxc parsing
is input-dependent. Reset can return spill chunks to mimalloc. Both happen
inside `open`, where the runtime can still reach a safepoint. Deallocation
and config parsing also use normal transitions.

The approach takes two ideas from Bun 1.5.0, [scoped AST storage](https://github.com/oven-sh/bun/blob/bun-v1.5.0/src/bun_alloc/ast_alloc.rs)
and [bounded retention](https://github.com/oven-sh/bun/blob/bun-v1.5.0/src/bun_alloc/MimallocArena.rs#L510-L574).
Here Truffle owns the workspace because a virtual thread can change carriers.
Oxc manages the chunks using the host's allocator.

### Strings and lifetimes

The frontend encodes UTF-16 source as UTF-8 once in the same native allocation
as the output descriptor. Oxc borrows that input. Where possible, literals,
module specifiers and unmodified template parts share the original immutable
source via a Truffle string slice. A slice smaller than one eighth of a source
over 64 Ki UTF-16 units requests a copy so that a small escaped value need not
retain a large file. Cooked WTF-8 values that live in the bump arena decode
directly into a Truffle string builder, including escaped lone surrogates.

The identifier table uses Oxc's packed hash to choose two candidate slots.
It rejects full hash and length mismatches before comparing the exact UTF-16
source range. A hit reuses both name forms required by GraalJS without
creating a Java substring. A miss stores the hash, spelling and Truffle
string. Each context keeps at most 64 identifiers
of up to 64 UTF-16 units each. Longer names leave the table at the end of
the parse. Eviction only affects reuse. Each occurrence builds its own
GraalJS node with independent scope and source positions.

### Diagnostics and limits

Negative statuses indicate bridge failures. They must not be
reported as guest syntax errors. Rust catches unwinding parser panics at the
boundary. This does not protect against stack exhaustion, process aborts,
out-of-memory failures or a faulty native library returning invalid pointers.
Use trusted inputs. The AST reader limits combined scope and expression
nesting to 128 levels. Each retained type tree has a separate depth limit
of 128 below its root. The shared visitor bounds recursive
expression, statement, binding and type walks before the semantic pass.
These limits apply after Oxc parsing and cannot bound parser recursion.

## Oxc AST execution

The CLI evaluates a single file in memory. Use `--entry` for file execution
with GraalJS CommonJS enabled. Both use the same Oxc parser and GraalJS translator.

| Area | Supported syntax |
| --- | --- |
| Declarations and scopes | `var`, `let`, `const`, nested array and object patterns, defaults, computed keys, rest, multiple declarators, shadowing and closures. Block functions follow the applicable strictness and Annex B settings. |
| Functions | Ordinary, async, generator and async generator functions, arrows, directives, `arguments`, optional and default parameters, erased receivers, `new.target`, overload signatures and direct JS `eval`. |
| Control flow | Conditionals, loops including `for…in`, `for…of` and `for await…of`, labels, jumps, `switch`, `throw`, `try`, `catch`, `finally` and `debugger`. Resource management uses the GraalJS option for `using` and `await using`. |
| Expressions | Literals including regex and bigint, escaped identifiers, tagged templates, sequence, comparison, arithmetic, logical and assignment operators, updates, optional chains, instantiation expressions and spread. |
| Objects and classes | Methods, accessors, computed keys, prototype definitions, constructors, parameter properties, fields, private names, static blocks, inheritance, `super`, standard decorators and auto-accessors. Type-only members disappear. |
| TypeScript declarations | Enums including reverse mappings and materialized const enums. Namespaces including dotted declarations, merges, live mutable exports and lexical shadowing. Qualified aliases, `import X = require(…)` and CommonJS `export =`. |
| TSX | Intrinsic and component tags, generic components, dotted names, fragments, text and entities, expression children, spreads, attributes and keys. |
| ES modules | Static named, default, namespace and side-effect imports. Exported bindings, aliases, re-exports, star and namespace exports, default expressions, named and anonymous default functions, quoted external names and `import.meta`. Imports and re-exports can use `with` attributes. |
| Async execution | `await` in async functions, async arrows and at module top level. Dynamic `import(specifier)` and `import(specifier, options)`, including JSON import attributes. |
| CommonJS | Lexical wrapper parameters, top-level `this` and `return`, `module.exports`, `require` (including synchronous ES modules) and `require.resolve`. Hashbangs preserve the original source offsets. |
| Generics | Type parameters on ordinary and async functions and arrows, including constraints and defaults. Explicit call type arguments, nested type applications and qualified names. Top-level type aliases and interfaces, including `export type Name = …` and `export interface Name …`. |
| Annotations | Primitive and literal types, references, arrays, tuples, unions, intersections, object and function types. Indexed access, mapped and conditional types, `infer`, type predicates and queries. Assertions with `as`, `satisfies`, `!` and angle brackets. Annotations never constrain incoming or returned JS values. |

This is a runtime frontend. Oxc checks syntax and binding rules. It does
not check the assignability of TypeScript types. No downlevel target,
legacy parameter decorators, legacy `emitDecoratorMetadata` or V8 intrinsics
are implemented. Oxc rejects `with` in TypeScript, including scripts.
Reserved import phases and unsupported syntax raise guest syntax errors.
The frontend rejects named script arguments, forced strict mode on scripts,
legacy const-as-var and ECMAScript versions before ES2021.
Function source reflection preserves the original TypeScript
text, including annotations.

### Decorator metadata

The Oxc frontend uses GraalJS's [TC39 decorator metadata](https://github.com/tc39/proposal-decorator-metadata)
implementation. All decorators for one class evaluation share a fresh
`context.metadata` object. Its prototype is the superclass's metadata, or
`null` when absent. A decorator can store a value directly or use the object
as a key in a private `WeakMap`.

```ts
function mark(_value: unknown, context: ClassDecoratorContext) {
    context.metadata.answer = 42;
}
@mark class Example {}
console.log(Example[Symbol.metadata].answer); // 42
```

GraalJS defines a non-enumerable own `[Symbol.metadata]` property on the
final constructor, including a decorator replacement, before static and
class initializers run. Undecorated subclasses inherit through the ordinary
constructor chain. The well-known symbol is available in ES2015 and later.
JavaScript decorator syntax and the `null` property on `Function.prototype`
require `js.ecmascript-version=staging`. Oxc accepts TypeScript decorators
with default JS settings. Decorators choose what to record. The engine
does not emit `design:type` annotations.

Regenerate GraalJS bytecode snapshots made with format version 1. The new
decorator operations and operands require snapshot format version 2.

### Experimental type hints

Enable `ts.type-hints` on the context and select Oxc AST execution.

```java
try (var context = Context.newBuilder("js", "ts")
        .allowExperimentalOptions(true)
        .option("ts.type-hints", "true")
        .build()) {
    var source = Source.newBuilder("ts", "function inc(n: number = 41): number { const y: number = n + 1; return y } inc", "inc.ts")
        .mimeType("application/typescript").buildLiteral();
    var inc = context.eval(source);
    assert inc.execute().asInt() == 42;
    assert inc.execute("x").asString().equals("x1");
}
```

The frontend reads direct `number`, `string`, `boolean` and `bigint` annotations
from Oxc while the source arena is live. Both interpreters guard the
evaluated value at each eligible site. The compiler can use the prediction
on the successful path. The first mismatch retires that guard and preserves
the original value. No expression is replayed. Later writes are unrestricted.

| Annotation site | Guarded value |
| --- | --- |
| Named parameter | Incoming argument, after evaluating any default. A pattern elsewhere in the parameter list does not suppress this guard. |
| Initialized `let`, `const` or `var` identifier | Initializer result, before the binding is written. |
| Synchronous function, method or arrow result | Each explicit return expression, including concise arrow bodies. |

Optional parameters, rest and destructured bindings, aliases, unions,
generic references and assertions produce no predictions. Bare returns,
fallthrough, constructors, async functions and generators have no return
guards. The option defaults to false. Strip and typed erasure never emit
guards. Instrumentation reparses keep the original settings without
retaining the context or native arena.

### JSX and TSX runtime

Use `.jsx` for JavaScript with JSX and `.tsx` for TypeScript with JSX.
The explicit MIME types `application/javascript+jsx` and `application/typescript+tsx`
take precedence over the extension. JavaScript JSX preserves unused imports
and rejects TypeScript annotations. TSX applies the configured TypeScript
import policy. The new JavaScript JSX grammar requires the matching Rust crate.

The frontend generates ordinary GraalJS
calls to the automatic runtime and imports only the helpers in use from
`<jsxImportSource>/jsx-runtime`. Single children use `jsx`, multiple or
spread children use `jsxs`, and fragments use `Fragment`. A `key` after
a spread selects `createElement` from the base source to preserve precedence.
The host supplies the runtime via normal module resolution. No packages
are installed. JSX text and attributes use Oxc's named entity table.

The automatic runtime is fixed for this frontend. Classic factory settings,
development helpers and per-file JSX pragmas are outside this configuration.
See [JsxTest](test/JsxTest.java) for a minimal standalone runtime.

### Parse for tooling

```java
var analysis = TypeScript.analyze(text, "component.tsx");
for (var ref : analysis.references()) {
    System.out.println(ref.specifier() + " " + ref.literal().text(text));
}
```

This entry point needs the native parser and accepts source text in memory.
The name selects the grammar. It creates no polyglot context, executable
GraalJS tree or call target and performs no module resolution. Results
survive arena release. The same API works in a build tool or a Native Image
builder with a matching shared library loaded.

* `module()` describes the parsed module goal. `types()` retains the original
  Oxc type spans and their owners.
* `references()` lists top-level static imports, re-exports and external
  import-equals declarations before elision. It includes both the decoded
  specifier and original literal and statement ranges. `typeOnly()` records
  explicit type-only syntax. Dynamic imports and ordinary calls are excluded.
* `comments()` gives the original comment ranges, including delimiters.
  All ranges are half-open UTF-16 indices. `AnalysisException.offset()`
  locates syntax diagnostics and returns -1 for unlocated errors.

Use these facts for dependency scanning and source-preserving edits.
Formatting, full token traversal and type checking require additional tooling.

### Erasure and retained type information

`TypeScript.declarations(text)` uses Oxc's declaration grammar and returns
a detached list of type nodes for a declaration file, including each whole
signature. It never resolves imports or produces executable code. The CLI
uses it for `--inspect` on `.d.ts`, `.d.mts` and `.d.cts`. Executable entry
points still apply ordinary runtime grammar. Oxc diagnostics apply even in
the presence of TypeScript checker suppression comments.


In [modules/generics.mts](modules/generics.mts), `read<number>(load<number>(42))`
calls each function with one value argument. Type arguments disappear before
execution. The interface and type alias add no JS bindings or module exports.

`OxcProgram.parse(source).types()` exposes a preorder list of `TypeScript.TypeNode`
records. The retained form is one flat array of integers per source. Accessing a
list element materializes its record and ranges on demand. Each node carries the Oxc kind, original span,
owner kind and span, and parent index in that list. Spans are half-open UTF-16
offsets into the original source. A root's parent is `-1`. This preserves the
difference between a direct `: number` annotation and a nested type argument
such as `Promise<number>`. Aliases remain unresolved. The compiler does
not specialize code based on these records.

The native and typed erasure paths share the Oxc type visitor, including for
type-only imports, export lists, receiver annotations and imported types such
as `import('./types').Box`. A type-only dependency never triggers a load.
Both support mixed specifiers such as `import { type T, make } from './factory'`.

### Selecting and loading modules

| Input | Execution |
| --- | --- |
| `.mts`, `.tsx` or `application/typescript+module` | Strict ES module. A `.cts` source must contain top-level `await` to use the module MIME type. |
| `.ts` with static import, export or `import.meta` | Strict ES module, including when all imports are erased. |
| `.ts` or `.cts` with top-level `await` | Strict ES module, including when CommonJS is enabled. |
| `.ts` without module syntax, or `.cts` without top-level `await` | GraalJS CommonJS when the host enables `js.commonjs-require`. Otherwise script evaluation. A `.cts` source here permits erased type-only declarations and rejects runtime static ES imports and exports. |

The actual file path takes precedence over the display name. A source with
only a file URI and content can use the URI as its base for imports. Host
file access remains subject to Truffle I/O permissions. Entry points do
not install a process-wide loader. To get the namespace from `Context.eval`,
enable `js.esm-eval-returns-exports`. CommonJS evaluation returns
`module.exports`.

The default `import.meta` object has `main === true` for an evaluated
TypeScript module entry. Dependencies loaded through static imports,
dynamic imports and `require()` receive `false`. A host-provided initializer
retains full control over `import.meta`. The explicit `.cts` CommonJS
wrapper permits top-level `new.target` and evaluates it to `undefined`.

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
  identifiers or quoted strings. Values must be strings. Oxc cooks quoted escapes. Duplicate
  keys and the older `assert` form are rejected. An unused value import
  still checks the attributes option even when it issues no load. Explicit
  type-only requests disappear before that check.
* To provide a custom module type or scheme, install a realm loader with
  `JSEngine.setModuleLoaderFactory` and `js.module-loader-factory=handler`.
  With import attributes enabled the loader receives `type`. Opt into extra
  keys by overriding `JSModuleLoader.supportsImportAttribute`. Unsupported keys
  are filtered before resolution. For example, a loader can resolve
  `import msg from "app:greeting" with { type: "messages", locale: "fr" }`.
  Override `DefaultESModuleLoader.resolveCustomModule` and return a cached,
  unevaluated record keyed by canonical specifier and supported attributes,
  or return `null` for normal resolution. This applies to static imports,
  re-exports, dynamic imports and the dependency checks for synchronous
  `require(esm)`. See [HostImportTest](test/HostImportTest.java).
* For local paths, prefer an exact file. Try suffixes `.mts`, `.ts`, `.tsx`,
  `.jsx`, `.mjs`, `.js` in order. Map a missing `.js` to `.ts`, `.tsx` or `.mts`,
  a missing `.jsx` to `.tsx`, and a missing `.mjs` to `.mts`. Try directory indexes last. A trailing slash selects the
  directory. With CommonJS enabled, `.cts` and `.cjs` follow the other
  suffixes, and a missing `.cjs` can select `.cts`. Unmapped packages and host
  hooks stay with the GraalJS resolver. The Bun 1.5.0 comparisons cover
  local files, including precedence when multiple candidates exist.
* The frontend builds a CommonJS function in IR with the parameter order from
  `CommonJSRequireBuiltin`. GraalJS creates the module and bound require
  objects, executes the wrapper, and caches by file in the current realm.
  A failed initialization removes its partial entry from that cache. Imported
  `.cts` files use GraalJS's CommonJS bridge unless promoted by top-level
  `await`. Imported `.ts`, `.tsx` and `.mts` files in an ES graph use module grammar.
* `import()` on its own leaves scripts and CommonJS wrappers in their
  original mode. The executing function keeps its source as the referrer,
  including after its parent returns. GraalJS runs the promise jobs and
  propagates loading and evaluation failures. The loader honors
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
* The loader rejects `import.source` and `import.defer`.
  The optional frontend does not register a general TS handler for arbitrary
  JS entry points or implement Bun's full package or tsconfig resolution.

### Execution and lifetime

1. `OxcParse` lends one UTF-8 source to Myna. Oxc owns the TypeScript
   grammar, AST layout and semantic checks. The shared bounded visitor also
   gathers Oxc semantic sizing statistics, avoiding another AST traversal.
   Debug builds compare the counts with Oxc. When the source contains
   `await`, the frontend can probe module grammar so that top-level
   `await(42)` selects a module. A property name or a nested await alone
   cannot promote a script. A script binding named `await` or a CommonJS
   top-level return can require another parse with the original grammar.
2. Oxc's arena contains the checked program, optional type facts, and a
   sparse list of byte offsets for elided imports, aliases and local type
   exports. For namespaces it also maps references to the relevant receiver
   using Oxc scopes and symbol identities. Myna exposes
   these through one lease. `SegmentOxcMemory` maps used chunks as read-only
   segments. Cooked strings can also reference the original source. The
   reader uses its UTF-16 offsets or decodes Oxc's WTF-8, preserving
   escaped lone surrogates.
3. `OxcScript`, `OxcFunctions`, `OxcFlow` and `OxcModules` read generated
   field offsets and discriminants. They construct the ordinary GraalJS
   parser tree for scripts, CommonJS and ES modules. Child scopes propagate
   captures before their parents close. Hoisted functions initialize before
   module evaluation. There is no TypeScript opcode stream, second AST
   representation on the Rust side or per-node native call.
4. `OxcTypes` validates and detaches the type data. `OxcParse` releases
   the native lease in a finally block before `JavaScriptTranslator`
   builds executable GraalJS nodes. Bytecode instrumentation can request
   a new parse from the original TypeScript source with the same import
   policy. No original native pointer or parser tree is retained for it.

Myna's generated bindings handle the parse-time open, handoff and release. A Truffle
cell calls those bindings from guest code. This frontend has no guest-time
native parser operation and no `@TruffleBoundary` around the AST reader.
A cell per AST access would add work at a point where a bounded load suffices.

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
allocation and other threads. For comparable measurements of the new reader,
use the [Elide baseline and JIT probes](bench/README.md#compare-each-change-with-elide).
The historical tables in this file at revision `e7a159147ba` used a different
native interface and parser selection.

## Strip and typed data flow

1. Explicit erasure uses `application/typescript+strip` or
   `application/typescript+typed`. The CLI exposes `--strip` and `--typed`.
2. Both modes share the Oxc parser setup and early-error checks with the
   AST reader. Each selects its own grammar goal. The shared visitor
   records erasure ranges and optionally captures nested type syntax.
3. Myna exposes counted, arena-backed arrays of 12-byte edits and 28-byte
   type facts. A fact holds the two spans, parent index and two numeric
   Oxc `AstType` IDs. Java resolves kind names from the generated table and
   converts UTF-8 offsets to half-open UTF-16 ranges. Strip mode skips facts.
   Neither mode serializes the tree, copies kind names or calls a transformer.
4. Java blanks erased syntax while preserving source length and line breaks.
   A semicolon keeps erased declarations from joining adjacent expressions.
   GraalJS parses the resulting JavaScript through Truffle's internal parser.
   The TS root retains the original source and detached type data. There is no
   process-wide transpilation cache.
5. `Program.hints()` selects direct number, string, boolean and bigint annotations.
   The side table records syntax only. Aliases are unresolved and assertions
   and union members produce no hints. A future consumer must check actual
   values and fall back to ordinary JS behavior. No compiler specialization
   is enabled here.

## Scope

Use small trusted inputs. The two-parser strip and typed path supports
examples with interfaces, aliases, annotations, generics, assertions and
whole and mixed type-only imports and exports. Runtime imports or exports select
module mode, as does an .mts name. A .cts name rejects runtime ESM syntax.
The file loader and CommonJS integration described above apply to Oxc
AST execution. Strip and typed modes still delegate the erased text to the JS parser.
Type checking is outside the frontend.

Strip and typed modes exclude enums, namespaces, decorators, parameter
properties and TSX. Strip and typed modes also conservatively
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
checks typed, strip and declaration projections, opens a TSX module,
rejects an expired borrow and reads an ES module with an anonymous default async arrow and an unused import.
It runs on both a platform thread and a continuation-backed virtual thread.
The smoke test links the Rust shared library and excludes the GraalJS engine.

### JIT and native allocation

With the Elide toolchain, `./check.sh` runs `TS_RELEASE=1 ./run.sh --jit-check`.
This verifies Tier 2 guest compilation on both interpreters on a virtual thread
with type hints enabled and disabled. The probe exercises all four
primitive annotations, then supplies mismatched and missing arguments after
compilation and verifies the number of side effects. Separate identity
functions isolate a parameter, a defaulted parameter, an initializer and
a return annotation. With Truffle's argument and return speculation disabled,
alternating a string and an object must cause one recompilation per function
with hints enabled and none with hints disabled.

The JVM uses Shenandoah and compact object headers. The harness links one shared mimalloc from the toolchain
and preloads it only into the test host. It verifies ownership of the FFM
input, descriptor, program, arena chunks, type data and unused import offsets.
Oxc uses the process allocator, so an embedder that already supplies mimalloc
can use its existing instance. Shenandoah manages the Java heap independently.

### Full Native Image guest

Use the Elide GraalVM with Shenandoah and runtime compilation support.
Build the mx dependencies and set the variables under [Quick cycle](#quick-cycle).
The full probe runs the frontend and GraalJS together. Its no-argument test
requires actual guest Tier 2 compilation under both interpreter settings.

```sh
export JAVA_HOME="$HOME/workspace/labs/WHIPLASH-main/.dev/toolchains/gvm/mise"
export PATH="$JAVA_HOME/bin:$PATH"
./svm/guest.sh
"$MX_ALT_OUTPUT_ROOT/ts-guest/oxc-myna-O2" "$HOME/workspace/labs/WHIPLASH-main/tools/smoketests/hello.ts"
```

Use `TS_IMAGE_OPT=b ./svm/guest.sh` for the faster image build. Use the
default optimized build for comparisons. The sample CLI evaluates trusted
files as strict modules with host file access. [OxcImage](svm/guest/OxcImage.java)
registers Myna's generated C bindings at image build time. The JVM uses
Myna’s generated FFM bindings. Both share ABI checks, one parse lease, the
same source offsets and type data, and the same GraalJS tree construction.
The standalone Native Image reader tests the low-level ABI separately.
