# AGENTS.md

## Overview
The `graaljs` repository contains two suites.

- `graal-js`: the GraalJS engine, implemented in Java on top of Truffle.
- `graal-nodejs`: a Node.js fork wired to GraalJS through Java and native glue.

Use **GitHub Issues** in [elide-dev/graaljs](https://github.com/elide-dev/graaljs/issues) for bug reports, feature requests and follow-up work. Reference GitHub issue numbers in commits and PRs. Do not file Jira tickets or require a Jira ID. For Graal or Truffle changes, use [elide-dev/graal](https://github.com/elide-dev/graal/issues).

Use **Bazel** through the repository's pinned Bazelisk launcher from the repository root for builds and tests. The launcher generates the Bazel workspace from suite metadata.

## Structure
```text
./
├── graal-js/                               # Core GraalJS suite
│   ├── mx.graal-js/                        # suite.py + custom mx commands
│   ├── src/com.oracle.truffle.js/          # Runtime, AST nodes, builtins, language entrypoints
│   ├── src/com.oracle.js.parser/           # JavaScript parser
│   ├── src/com.oracle.truffle.js.test/     # JUnit + JS regression tests
│   ├── test/                               # Test262 / V8 / Nashorn expectations and smoke tests
│   └── benchmarks/                         # Compiler and interpreter benchmarks
├── graal-nodejs/                           # Graal Node.js suite
│   ├── mx.graal-nodejs/                    # suite.py + custom mx commands
│   ├── mx.graal-nodejs/com.oracle.truffle.trufflenode/      # Java bridge to GraalJS
│   ├── mx.graal-nodejs/com.oracle.truffle.trufflenode.test/ # Java tests for the bridge
│   ├── src/                                # Upstream-ish Node.js native sources
│   ├── lib/                                # Node.js JS standard library
│   ├── deps/                               # Vendored dependencies
│   ├── test/                               # Upstream Node.js tests
│   └── test/graal/                         # Graal-specific Node.js tests
└── docs/                                   # Contributor + user docs
```

## Where to look
| Task | Location | Notes |
|------|----------|-------|
| Build and setup | `docs/Building.md`, `docs/contributor/Testing.md` | Start here for repo-level build and engine test instructions. |
| GraalJS suite metadata and commands | `graal-js/mx.graal-js/suite.py`, `graal-js/mx.graal-js/mx_graal_js.py` | Read these first for project names, distributions, gate tasks, and custom commands. |
| GraalJS runtime and semantics | `graal-js/src/com.oracle.truffle.js/src/com/oracle/truffle/js/{runtime,nodes,builtins,lang}` | Main engine implementation. |
| GraalJS parser | `graal-js/src/com.oracle.js.parser/`, `graal-js/src/com.oracle.truffle.js.parser/` | Parser and parser integration layers. |
| GraalJS tests | `graal-js/src/com.oracle.truffle.js.test/`, `graal-js/test/` | JUnit, JS regression tests, and Test262/V8/Nashorn expectations. |
| Graal Node.js suite metadata and commands | `graal-nodejs/mx.graal-nodejs/suite.py`, `graal-nodejs/mx.graal-nodejs/mx_graal_nodejs.py` | Read these before touching build logic, launchers, or CI-facing tests. |
| Graal Node.js Java bridge | `graal-nodejs/mx.graal-nodejs/com.oracle.truffle.trufflenode/src/com/oracle/truffle/trufflenode/` | Java bridge and runtime integration. |
| Graal Node.js native/runtime code | `graal-nodejs/src/`, `graal-nodejs/lib/` | Mostly upstream Node.js layout and conventions. |
| Node.js tests | `graal-nodejs/test/README.md`, `graal-nodejs/test/`, `graal-nodejs/BUILDING.md` | Upstream Node.js test harness and subsystem layout. |
| Graal-specific Node.js tests | `graal-nodejs/test/graal/` | Mocha tests, instrumentation tests, and addon-facing regressions. |
| User-facing docs | `docs/user/` | User guides, compatibility notes, and configuration reference. |

## Conventions
- Read `ci/elide/bin/bazel`, `ci/elide/target.bazelrc` and `.github/workflows/rules-mx-fork-tip.yml` for the build and test configuration.
- Use the pinned Graal revision by default. To test local Graal changes, set `GRAAL_SOURCE` to the absolute path of that checkout.
- Keep `MX_ALT_OUTPUT_ROOT` unset for Bazel. The generator resolves suite paths relative to a temporary workspace.
- Keep generated output outside the source checkout. Do not run `mx sforceimports`.
- The root and Graal Node.js Python configurations disable Black. Do not assume automatic Python formatting is configured.

## Anti-patterns
- Do not edit generated files under `mxbuild/` or `graal-nodejs/out/`.
- Do not treat `graal-nodejs/src/`, `graal-nodejs/lib/` or `graal-nodejs/deps/` (with the exception of `graal-nodejs/deps/v8/src/graal`) as greenfield code. These files are upstream imports; keep diffs minimal and preserve upstream style.
- Do not update `graal-js/test/test262.json`, `graal-js/test/testV8.json` or `graal-js/test/testNashorn.json` unless you are intentionally changing expected failures or enabling new coverage.

## Commands

Run the GraalJS CI targets from the repository root.

```bash
bazelisk build //graal/graaljs:build
bazelisk test //graal/graaljs:test
```

For local execution without remote services, set `GRAAL_BAZEL_REMOTE=off`. Use `bazelisk query` to discover additional targets. Report any missing coverage explicitly. The GraalJS smoke target does not establish Graal Node.js compatibility.

## Notes
- Consult the relevant `suite.py` and `mx_*.py` files when inspecting metadata used by the Bazel generator.
- When fixing a GraalJS runtime bug, add the closest regression test under `graal-js/src/com.oracle.truffle.js.test/js/` or a JUnit test under `graal-js/src/com.oracle.truffle.js.test/src/`. Use descriptive regression names or GitHub issue numbers. Preserve existing upstream test names.
- When fixing Graal-specific Node.js behavior, prefer `graal-nodejs/test/graal/unit/` for focused regressions and `graal-nodejs/test/graal/instrument/` for instrumentation-specific behavior.
- When fixing Node.js compatibility, add or update tests under the relevant upstream-style subtree in `graal-nodejs/test/`.
- Keep local checks focused and use PR CI for the full gate.
- Native addon builds often need the source tree as `nodedir`. If `npm` or `node-gyp` must compile against this checkout, pass `--nodedir=<path-to-graal-nodejs>`.
