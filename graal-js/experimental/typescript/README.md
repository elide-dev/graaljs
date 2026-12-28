# Experimental TypeScript frontend for GraalJS

This standalone Truffle language accepts explicit `ts` sources. All native bindings,
parsing, metadata, and tests live here. The only engine change extracts JavaScriptLanguage.createParsedProgram
so translated scripts use the existing JS interop boundary. The regular GraalJS
build has no Rust, Myna or TypeScript dependency.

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
```

All three executions print 42. Inspection prints the preorder type tree and three
numeric guard candidates without executing the program. After frontend changes,
rerun just the last command of interest. Cargo generates Rust ABI checks and
Java FFM bindings from `typescript.seam`. The runner compiles the adapter against
the local engine and enables native access for this JVM.

```sh
cargo test --locked
cargo clippy --locked --all-targets -- -D warnings
./run.sh
NODE_TS_FIXTURES="$HOME/workspace/testsuite/suites/node/test/fixtures/typescript" ./run.sh
```

The no-argument runner tests direct IR, strip and typed modes on the AST and bytecode
interpreters. The optional fixture path adds parse-only checks on nine supported
and five unsupported or invalid Node inputs in strip and typed modes.

## Single-parse path

Select `application/typescript+ir` or `--ir`. This is an explicit script-only
experiment for unescaped identifiers, numeric literals, parentheses, binary
arithmetic (+, -, *, /, %), expression statements and single-binding const
declarations with an optional number annotation. It rejects unsupported nodes,
directives, modules, named script arguments and forced strict mode. There is
no automatic retry through the strip path. This keeps parse counts observable.

* Java validates the original string and passes UTF-8 in confined native memory.
  Oxc parses once. A bounded walk emits a compact postorder stream into an
  arena vector in the same bump allocator. The AST remains private to Rust.
* Myna generates the Rust record and Java FFM layout, offsets, and downcalls
  from `typescript.seam`. The output is a borrowed slice of 24-byte records.
  Java reads it in place. No serialized tree, intermediate JS text or per-node
  native calls are needed. The input encoding, record creation, Java IR and
  retained type nodes still allocate. Non-ASCII input also needs an offset map.
* DirectIR builds scopes, a FunctionNode and source-aligned type metadata.
  A finally block releases the arena before translation, including on duplicate
  declarations. Failed lowering drops the arena on the Rust side. The resulting
  tree contains no borrowed native memory.
* JavaScriptTranslator.translateFunction selects the AST or bytecode translator.
  The ordinary JS parser and its early-error checks are bypassed. This path
  needs more validation before accepting untrusted programs. In particular the
  bytecode translator here uses the function entry point instead of the standard
  source-wide script entry point.

### Local parse benchmark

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

Local medians across three fresh JVMs per row, GraalVM 25.7.0-elide.17,
512 MiB fixed heap, optimized Rust, 600 parses per batch for two declarations
and 120 for 64. Times are microseconds per parse. Allocation is bytes per
parse on the Java caller thread.

| Interpreter | Declarations | Strip µs | Typed µs | Direct µs | Typed bytes | Direct bytes |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| AST | 2 | 9.09 | 9.44 | 5.49 | 12,160 | 6,824 |
| AST | 64 | 54.02 | 62.95 | 29.10 | 158,680 | 83,544 |
| Bytecode | 2 | 4.61 | 5.19 | 3.17 | 13,760 | 7,520 |
| Bytecode | 64 | 69.55 | 77.81 | 42.89 | 175,952 | 99,760 |

## Strip and typed data flow

1. `TypeScriptLanguage` selects strip mode for `application/typescript` (default)
   and typed mode for `application/typescript+typed`. The file runner defaults
   to typed mode for experimentation.
2. Oxc parses the original TypeScript once. A visitor records erasure ranges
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
There is no TypeScript dependency loader, CommonJS host, TSX, type checker,
native-image integration or complete module detection.

Enums, namespaces, decorators, parameter properties and mixed type specifiers
are outside this subset. Some valid TypeScript will fail parsing. Erasure
around line breaks, directives and ambiguous expressions still needs broader
differential testing before relying on semantic equivalence.
