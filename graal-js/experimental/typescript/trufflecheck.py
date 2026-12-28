#!/usr/bin/env python3
"""Check the TS adapter and its GraalJS integration points after run.sh compiles the bindings."""

from collections import Counter
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from zipfile import ZipFile


ROOT = Path(__file__).resolve().parent
SUITE = ROOT.parent.parent
ENGINE = Path("../../src/com.oracle.truffle.js/src/com/oracle/truffle/js/lang/JavaScriptLanguage.java")
PARSER = Path("../../src/com.oracle.truffle.js.parser/src/com/oracle/truffle/js/parser")
BYTECODE = PARSER / "BytecodeSourceUnit.java"
EVALUATOR = PARSER / "GraalJSEvaluator.java"
COMMON_JS = ENGINE.parents[1] / "builtins/commonjs"
LOADER = ENGINE.parents[1] / "runtime/objects/DefaultESModuleLoader.java"
HOST_DRIVERS = {Path("java/Spike.java"), Path("java/ParseBench.java")}

# Existing engine diagnostics at 4f62a908c5e. Match one occurrence per reviewed
# file, rule and source line. No TS implementation file is exempt.
BASELINE = Counter([
    (ENGINE, "TruffleDeprecatedApi", "assert curContext.getLanguageOptions().equals(JSLanguageOptions.fromOptionValues(env.getSandboxPolicy(), env.getOptions()));"),
    (ENGINE, "TruffleDeprecatedApi", "SandboxPolicy policy = env.getSandboxPolicy();"),
    (ENGINE, "TruffleHostInterop", "public static JSContext getJSContext(Context context) {"),
    (ENGINE, "TruffleHostInterop", "public static JSRealm getJSRealm(Context context) {"),
    (BYTECODE, "TruffleRestrictedApi", "System.out.println(root.dump());"),
    (EVALUATOR, "TruffleNodeChildren", "Object scope = nodeLibrary.getScope(locationNode, frame, true);"),
])

# Same releases and SHA-256 pins as Myna's tools/trufflecheck.json.
CHECKER = (
    "https://maven.elide.dev/dev/elide/trufflecheck-errorprone/0.2.0/trufflecheck-errorprone-0.2.0.jar",
    "5a2296d8cdad363e1f19991e3805feafc4d55930696e8680218b129fa10f4787",
)
ERROR_PRONE = (
    "https://repo.maven.apache.org/maven2/com/google/errorprone/error_prone_core/2.51.0/error_prone_core-2.51.0-with-dependencies.jar",
    "9a6aee2aa413500ac9314bfb22a30b6a4992aeb1156ddfd5f8d5c3dc280f1af1",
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

    # Compile all checks as warnings so a finding in one class does not stop
    # analysis of later classes. Every finding outside the baseline fails below.
    flags = ["-XepDisableAllChecks", "-XepOpt:Trufflecheck:language.scope=com.oracle.truffle.js"]
    flags.extend(f"-Xep:{rule}:WARN" for rule in rules)
    exports = "api code comp file main model parser processing tree util".split()
    cp = subprocess.check_output(["mx", "classpath", "GRAALJS", "TRUFFLE_RUNTIME"], cwd=SUITE, text=True).strip()
    dest = output / "ts-trufflecheck"
    dest.mkdir(parents=True, exist_ok=True)
    command = [
        "javac", "-J-Duser.language=en", "-J-Duser.country=US",
        *(f"-J--add-exports=jdk.compiler/com.sun.tools.javac.{part}=ALL-UNNAMED" for part in exports),
        *(f"-J--add-opens=jdk.compiler/com.sun.tools.javac.{part}=ALL-UNNAMED" for part in ("code", "comp")),
        "-XDcompilePolicy=simple", "--should-stop=ifError=FLOW", "-proc:none", "-Xmaxwarns", "10000",
        "-processorpath", os.pathsep.join(map(str, (error_prone, checker))),
        "-Xplugin:ErrorProne " + " ".join(flags),
        "-cp", cp + os.pathsep + str(output / "ts"), "-d", dest, *sources,
    ]
    run = subprocess.run(command, cwd=ROOT, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    log = dest / "javac.log"
    log.write_text(run.stdout)
    findings = Counter()
    for match in re.finditer(r"^(.+\.java):(\d+): warning: \[(Truffle\w+)\]", run.stdout, re.MULTILINE):
        file, line, rule = match.groups()
        source = (ROOT / file).read_text().splitlines()[int(line) - 1].strip()
        findings[Path(file), rule, source] += 1
    if run.returncode or findings != BASELINE:
        print(run.stdout, file=sys.stderr)
        for key in (findings - BASELINE).elements():
            print("New finding", *key, file=sys.stderr)
        for key in (BASELINE - findings).elements():
            print("Missing baseline diagnostic", *key, file=sys.stderr)
        sys.exit(f"trufflecheck failed. See {log}")
    print(f"PASS trufflecheck 0.2.0, {len(rules)} rules, {len(sources)} files, {sum(findings.values())} existing engine diagnostics, no new findings")


if __name__ == "__main__":
    if not os.getenv("MX_ALT_OUTPUT_ROOT"):
        sys.exit("Set MX_ALT_OUTPUT_ROOT and run ./run.sh first")
    root = Path(os.environ["MX_ALT_OUTPUT_ROOT"]).resolve()
    if not (root / "ts/com/oracle/truffle/js/typescript/TsNativesFFM.class").is_file():
        sys.exit("Run ./run.sh first to compile the generated Myna bindings")
    default_cache = Path("/build/caches") if Path("/build/caches").is_dir() else Path(os.getenv("XDG_CACHE_HOME", Path.home() / ".cache"))
    cache = Path(os.getenv("TRUFFLECHECK_CACHE", default_cache / "trufflecheck"))
    implementation = sorted(path.relative_to(ROOT) for path in (ROOT / "java").rglob("*.java"))
    sources = [p for p in implementation if p not in HOST_DRIVERS]
    if Path("java/TypeScriptLanguage.java") not in sources:
        sys.exit("Missing TypeScript language sources")
    analyze(root, cache, [*sources, ENGINE, BYTECODE, PARSER / "JavaScriptTranslator.java", EVALUATOR, LOADER, LOADER.with_name("JSModuleData.java"),
                          COMMON_JS / "CommonJSRequireBuiltin.java", COMMON_JS / "NpmCompatibleESModuleLoader.java",
                          COMMON_JS / "CommonJSResolveBuiltin.java", COMMON_JS / "GlobalCommonJSRequireBuiltins.java"])
