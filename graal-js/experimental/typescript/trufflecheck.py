#!/usr/bin/env python3
"""Check the TS adapter and its GraalJS integration points using the mx distributions."""

import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parent
SUITE = ROOT.parent.parent
JS = Path("../../src/com.oracle.truffle.js/src/com/oracle/truffle/js")
PARSER = Path("../../src/com.oracle.truffle.js.parser/src/com/oracle/truffle/js/parser")
PARSER_IR = Path("../../src/com.oracle.js.parser/src/com/oracle/js/parser/ir")
# Include each marked package in full, without pulling in unmarked subpackages.
MARKED_PACKAGES = [
    Path("java/com/oracle/truffle/js/typescript"),
    JS / "api",
    JS / "builtins/commonjs",
    JS / "decorators",
    JS / "lang",
    JS / "nodes/module",
]
ENGINE_SOURCES = [
    JS / "runtime/JSContext.java",
    JS / "runtime/JSRealm.java",
    JS / "runtime/Symbol.java",
    JS / "runtime/Strings.java",
    JS / "runtime/builtins/JSModuleNamespace.java",
    JS / "runtime/objects/DefaultESModuleLoader.java",
    JS / "runtime/objects/JSModuleData.java",
    JS / "nodes/NodeFactory.java",
    JS / "nodes/access/HasPropertyCacheNode.java",
    JS / "nodes/access/PropertyCacheNode.java",
    JS / "nodes/access/PropertyGetNode.java",
    JS / "nodes/access/PropertySetNode.java",
    JS / "nodes/arguments/AccessIndexedArgumentNode.java",
    JS / "nodes/bytecode/JSBytecodeRootNode.java",
    JS / "nodes/function/ClassDefinitionNode.java",
    JS / "nodes/unary/TypeHintNode.java",
    PARSER / "BytecodeFactory.java",
    PARSER / "BytecodeSnapshot.java",
    PARSER / "BytecodeSourceUnit.java",
    PARSER / "BytecodeTranslator.java",
    PARSER / "GraalJSEvaluator.java",
    PARSER / "GraalJSTranslator.java",
    PARSER / "JavaScriptTranslator.java",
    PARSER_IR / "IdentNode.java",
    PARSER_IR / "ReturnNode.java",
    PARSER_IR / "Symbol.java",
    PARSER_IR / "TypeHint.java",
]

# Same releases and SHA-256 pins as Myna's tools/trufflecheck.json.
CHECKER = (
    "https://maven.elide.dev/dev/elide/trufflecheck-errorprone/0.2.0/trufflecheck-errorprone-0.2.0.jar",
    "5a2296d8cdad363e1f19991e3805feafc4d55930696e8680218b129fa10f4787",
)
ERROR_PRONE = (
    "https://repo.maven.apache.org/maven2/com/google/errorprone/error_prone_core/2.51.0/error_prone_core-2.51.0-with-dependencies.jar",
    "9a6aee2aa413500ac9314bfb22a30b6a4992aeb1156ddfd5f8d5c3dc280f1af1",
)

NULLAWAY = (
    "https://repo.maven.apache.org/maven2/com/uber/nullaway/nullaway/0.14.4/nullaway-0.14.4.jar",
    "98c2efffc689fe6061b62da5390f6bbd53ddd88445b22d46e8946665669044ed",
)
DATAFLOW = (
    "https://repo.maven.apache.org/maven2/org/checkerframework/dataflow-nullaway/4.3.1/dataflow-nullaway-4.3.1.jar",
    "dc7b9ceddc9a68a1ffa9d66b5d62967ca3843712a671127c5a6c184f23a4f940",
)
CHECKER_QUAL = (
    "https://repo.maven.apache.org/maven2/org/checkerframework/checker-qual/4.3.1/checker-qual-4.3.1.jar",
    "66c061a19e20fb005c173169534aba7bf78e904a8a6da6fe8c6e97d277f6d347",
)


def artifact(cache, url, digest):
    jar = cache / url.rsplit("/", 1)[1]
    if not jar.exists():
        cache.mkdir(exist_ok=True, parents=True)
        with tempfile.TemporaryDirectory(dir=cache) as tmp:
            download = Path(tmp) / jar.name
            subprocess.run(["curl", "-fsSL", "--retry", "2", "-o", download, url], check=True)
            if hashlib.sha256(download.read_bytes()).hexdigest() != digest:
                sys.exit(f"Checksum mismatch for {url}")
            download.replace(jar)
    if hashlib.sha256(jar.read_bytes()).hexdigest() != digest:
        sys.exit(f"Checksum mismatch for cached {jar}")
    return jar


def analyze(output, cache, sources):
    checker = artifact(cache, *CHECKER)
    error_prone = artifact(cache, *ERROR_PRONE)
    with ZipFile(checker) as plugin:
        services = plugin.read("META-INF/services/com.google.errorprone.bugpatterns.BugChecker").decode()
    rules = [name.rsplit(".", 1)[1] for name in services.split()]
    if len(set(rules)) != 38:
        sys.exit("Unexpected trufflecheck rule inventory")

    flags = ["-XepDisableAllChecks", "-XepOpt:Trufflecheck:language.scope=com.oracle.truffle.js"]
    flags.extend(f"-Xep:{rule}:ERROR" for rule in rules)
    flags.extend([
        "-Xep:NullAway:ERROR", "-XepOpt:NullAway:OnlyNullMarked=true", "-XepOpt:NullAway:JSpecifyMode=true",
        # The Truffle DSL processor does not propagate nullable parameters to generated factories.
        "-XepOpt:NullAway:TreatGeneratedAsUnannotated=true",
        "-XepOpt:NullAway:CustomGeneratedCodeAnnotations=com.oracle.truffle.api.dsl.GeneratedBy",
    ])
    exports = "api code comp file main model parser processing tree util".split()
    cp = subprocess.check_output(["mx", "classpath", "GRAALJS_TYPESCRIPT", "TRUFFLE_RUNTIME"], cwd=SUITE, text=True).strip()
    jspecify = subprocess.check_output(["mx", "classpath", "JSPECIFY"], cwd=SUITE, text=True).strip()
    plugins = [error_prone, checker, jspecify, *(artifact(cache, *dep) for dep in (NULLAWAY, DATAFLOW, CHECKER_QUAL))]
    dest = output / "ts-trufflecheck"
    dest.mkdir(parents=True, exist_ok=True)
    command = [
        "javac", "-J-Duser.language=en", "-J-Duser.country=US",
        *(f"-J--add-exports=jdk.compiler/com.sun.tools.javac.{part}=ALL-UNNAMED" for part in exports),
        *(f"-J--add-opens=jdk.compiler/com.sun.tools.javac.{part}=ALL-UNNAMED" for part in ("code", "comp")),
        "-XDcompilePolicy=simple", "--should-stop=ifError=FLOW", "-proc:none", "-Xmaxerrs", "10000",
        "-processorpath", os.pathsep.join(map(str, plugins)),
        "-Xplugin:ErrorProne " + " ".join(flags),
        "-cp", cp + os.pathsep + jspecify, "-d", dest, *sources,
    ]
    run = subprocess.run(command, cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    log = dest / "javac.log"
    log.write_text(run.stdout)
    if run.returncode:
        print(run.stdout, file=sys.stderr)
        sys.exit(f"trufflecheck failed. See {log}")
    print(f"PASS trufflecheck 0.2.0 ({len(rules)} rules) and NullAway 0.14.4 (JSpecify), {len(sources)} files, no findings")


if __name__ == "__main__":
    if not os.getenv("MX_ALT_OUTPUT_ROOT"):
        sys.exit("Set MX_ALT_OUTPUT_ROOT to the mx build output root")
    root = Path(os.environ["MX_ALT_OUTPUT_ROOT"]).resolve()
    default_cache = Path("/build/caches") if Path("/build/caches").is_dir() else Path(os.getenv("XDG_CACHE_HOME", Path.home() / ".cache"))
    cache = Path(os.getenv("TRUFFLECHECK_CACHE", default_cache / "trufflecheck"))
    sources = {path.relative_to(ROOT) for path in (ROOT / "java").rglob("*.java")}
    for package in MARKED_PACKAGES:
        directory = ROOT / package
        if "@NullMarked" not in (directory / "package-info.java").read_text().splitlines():
            sys.exit(f"Missing @NullMarked on {package}")
        sources.update(package / path.name for path in directory.glob("*.java"))
    if Path("java/com/oracle/truffle/js/typescript/TypeScriptLanguage.java") not in sources:
        sys.exit("Missing TypeScript language sources")
    analyze(root, cache, [*sorted(sources), *ENGINE_SOURCES])
