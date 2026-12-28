# Experimental TypeScript frontend for GraalJS

This standalone Truffle language accepts explicit `ts` sources. All native bindings,
parsing, metadata, and tests live here. The only engine change extracts
`JavaScriptLanguage.createParsedProgram` so translated scripts use the existing
JS interop boundary. The regular GraalJS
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
./run.sh
./check.sh
NODE_TS_FIXTURES="$HOME/workspace/testsuite/suites/node/test/fixtures/typescript" ./check.sh
```

The no-argument runner tests direct IR, strip and typed modes on the AST and bytecode
interpreters. The optional fixture path adds parse-only checks on nine supported
and five unsupported or invalid Node inputs in strip and typed modes.

## Checks before extending the grammar

`./check.sh` checks Rust formatting, Clippy with warnings as errors, native
tests and the Java integration suite against both debug and optimized native
libraries. The script runs locally after the mx build. It is independent of
the default JS build and CI. For rapid iteration, `./run.sh` runs just the
Java suite against one build. Test sources are separate from the runner.

| Contract | Evidence |
| --- | --- |
| Only the Rust seam handles raw pointers | Crate lint policy and Clippy require explicit, documented unsafe blocks. |
| Native and JVM bindings agree | Myna layout assertions, startup fingerprint comparison and a mismatch test. A native fixture fixes the numeric wire tags and operand order. |
| A parse owns its output independently | Native tests discard input before reading records, check empty results on errors, and free both successful and diagnostic buffers. Four JVM workers compare metadata across 400 independent parses per build. |
| Record decoding checks structure | BoundaryTest injects unknown tags, partial stacks, truncated results, invalid counts, parent indices and UTF-8 boundaries. |
| JS behavior agrees on the tested subset | FrontendTest compares 320 arithmetic programs with ordinary GraalJS on each interpreter, including NaN, infinity and signed zero. It also checks lexical scope, option guards, invalid syntax and source offsets. |
| Type information cannot change execution | Hints are descriptive. Tests pass a string to a number-annotated function and check JS concatenation. |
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
Use trusted inputs. The 128-level expression limit applies during direct
lowering, after parsing. It does not bound Oxc parser recursion.

## Single-parse path

Select `application/typescript+ir` or `--ir`. This is an explicit script-only
experiment for unescaped identifiers, numeric literals, parentheses, binary
arithmetic (+, -, *, /, %), expression statements and single-binding const
declarations with an optional number annotation. It rejects unsupported nodes,
directives, modules, named script arguments, forced strict mode, legacy
const-as-var and ECMAScript versions before ES2021. There is
no automatic retry through the strip path. This keeps parse counts observable.

* Java validates the original string and passes UTF-8 in confined native memory.
  Oxc parses once. Its semantic pass checks early errors before any records
  are published. A bounded walk emits a compact postorder stream into an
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

Local medians after enabling Oxc semantic checks, three fresh JVMs per row, GraalVM 25.7.0-elide.17,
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
There is no TypeScript dependency loader, CommonJS host, TSX, type checker,
native-image integration or complete module detection.

Enums, namespaces, decorators, parameter properties and mixed type specifiers
are outside this subset. The frontend also conservatively rejects assertions
that could turn strings into directives or an arrow expression into a block.
Some valid TypeScript will fail parsing. Erasure
around line breaks, directives and ambiguous expressions still needs broader
differential testing before relying on semantic equivalence.
