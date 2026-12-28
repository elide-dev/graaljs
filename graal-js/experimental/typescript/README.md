# Experimental TypeScript frontend for GraalJS

This standalone Truffle language accepts explicit `ts` sources. All native bindings,
parsing, metadata, and tests live here. The regular GraalJS build and `js` language
remain unchanged.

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
```

Both executions print 42. Inspection prints the preorder type tree and three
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

The no-argument runner tests strip and typed modes on the AST and bytecode
interpreters. The optional fixture path adds parse-only checks on nine supported
and five unsupported or invalid Node inputs per configuration.

## Data flow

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

Use small trusted inputs. This is a two-parser JVM prototype. It supports
examples with interfaces, aliases, annotations, generics, assertions and
whole type-only imports and exports. Runtime imports or exports select
module mode, as does an .mts name. A .cts name rejects runtime ESM syntax.
There is no TypeScript dependency loader, CommonJS host, TSX, type checker,
native-image integration or complete module detection.

Enums, namespaces, decorators, parameter properties and mixed type specifiers
are outside this subset. Some valid TypeScript will fail parsing. Erasure
around line breaks, directives and ambiguous expressions still needs broader
differential testing before relying on semantic equivalence.
