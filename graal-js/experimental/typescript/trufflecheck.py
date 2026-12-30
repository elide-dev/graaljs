#!/usr/bin/env python3
"""Run Error Prone, Trufflecheck and NullAway against the repository's Java sources."""

import argparse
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
REPO = SUITE.parent
NODE = REPO / "graal-nodejs"
# Only full local checkouts analyze the deprecated GraalNode bridge.
CHECK_NODE = not os.getenv("CI") and (NODE / "mx.graal-nodejs/suite.py").is_file()
DEMO = SUITE / "test/maven-demo"
LANGUAGE_PROJECTS = (
    "com.oracle.js.parser", "com.oracle.truffle.js", "com.oracle.truffle.js.parser",
    "com.oracle.truffle.js.annotations", "com.oracle.truffle.js.codec", "com.oracle.truffle.js.runtime.doubleconv",
)
ENGINE_DISTS = ("GRAALJS_TYPESCRIPT", "TRUFFLE_RUNTIME")
HOST_DISTS = (
    "GRAALJS_SCRIPTENGINE_TESTS", "JS_DEBUG_TESTS", "SDK_JS_TESTS", "JS_INTEROP_MICRO_BENCHMARKS",
    "GRAALJS_FUZZILLI_LAUNCHER", "TRUFFLE_JS_TESTS", "WASM", "GRAALJS_LAUNCHER",
)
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


def sources(frontend):
    paths_to_check = ["*.java"]
    if frontend or not CHECK_NODE:
        paths_to_check.append(":(exclude)graal-nodejs/**")
    paths = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard", "--", *paths_to_check], cwd=REPO,
    )
    groups = {name: [] for name in ("language", "host", "standalone", "demo")}
    marked = {}
    packages = {}
    for filename in sorted(set(os.fsdecode(paths).split("\0")) - {""}):
        path = REPO / filename
        if not path.is_file():
            continue
        project = path.relative_to(SUITE / "src").parts[0] if path.is_relative_to(SUITE / "src") else None
        if project in LANGUAGE_PROJECTS or path.is_relative_to(ROOT / "java") or path.is_relative_to(ROOT / "generated"):
            group = "language"
        elif frontend:
            continue
        elif path.is_relative_to(DEMO):
            group = "demo"
        elif path.is_relative_to(NODE / "mx.graal-nodejs/com.oracle.truffle.trufflenode") and path.name not in ("GraalJSAccess.java", "Options.java"):
            group = "language"
        else:
            group = "host"
        source = path.read_text(encoding="utf-8")
        package = re.search(r"^package\s+([\w.]+)\s*;", source, re.MULTILINE)
        if package:
            name = package[1]
            if path.name == "package-info.java" and "@NullMarked" in source.splitlines():
                marked[name] = path
            packages.setdefault(group, set()).add(name)
        elif path.name != "module-info.java":
            group = "standalone"
        groups[group].append(path)
    missing = set().union(*packages.values()) - marked.keys()
    if missing:
        sys.exit("Missing @NullMarked package-info.java for " + ", ".join(sorted(missing)))
    if ROOT / "java/com/oracle/truffle/js/typescript/TypeScriptLanguage.java" not in groups["language"]:
        sys.exit("Missing TypeScript language sources")
    # Split packages such as the TypeScript adapter and its tests need the same default in both javac passes.
    for group, names in packages.items():
        groups[group] = sorted(set(groups[group]) | {marked[name] for name in names})
    print(f"Checking {len(set().union(*groups.values()))} Java files, {len(marked)} @NullMarked packages", flush=True)
    return {group: paths for group, paths in groups.items() if paths}


def build(frontend):
    if frontend:
        subprocess.run(["mx", "build", "--dependencies", ",".join(ENGINE_DISTS)], cwd=SUITE, check=True)
    else:
        command = ["mx", "--dy", "/wasm", "build", "--dependencies"]
        subprocess.run([*command, ",".join(ENGINE_DISTS + HOST_DISTS)], cwd=SUITE, check=True)
        if CHECK_NODE:
            subprocess.run([*command, "TRUFFLENODE_TEST"], cwd=NODE, check=True)


def classpath(suite, *dists, wasm=False):
    command = ["mx", *(["--dy", "/wasm"] if wasm else []), "classpath", *dists]
    return subprocess.check_output(command, cwd=suite, text=True).strip()


def analyze(output, cache, frontend):
    groups = sources(frontend)
    checker = artifact(cache, *CHECKER)
    error_prone = artifact(cache, *ERROR_PRONE)
    with ZipFile(checker) as plugin:
        services = plugin.read("META-INF/services/com.google.errorprone.bugpatterns.BugChecker").decode()
    rules = [name.rsplit(".", 1)[1] for name in services.split()]
    if len(set(rules)) != 38:
        sys.exit("Unexpected trufflecheck rule inventory")

    flags = ["-XepDisableAllChecks", *(f"-Xep:{rule}:ERROR" for rule in rules)]
    flags.extend([
        "-Xep:NullAway:ERROR", "-XepOpt:NullAway:JSpecifyMode=true", "-XepOpt:NullAway:AssertsEnabled=true",
        # The Truffle DSL processor does not propagate nullable parameters to generated factories.
        "-XepOpt:NullAway:TreatGeneratedAsUnannotated=true",
        "-XepOpt:NullAway:CustomGeneratedCodeAnnotations=com.oracle.truffle.api.dsl.GeneratedBy",
    ])
    exports = "api code comp file main model parser processing tree util".split()
    jspecify = classpath(SUITE, "JSPECIFY")
    plugins = [error_prone, checker, jspecify, *(artifact(cache, *dep) for dep in (NULLAWAY, DATAFLOW, CHECKER_QUAL))]
    dists = ENGINE_DISTS if frontend else ENGINE_DISTS + HOST_DISTS
    cp = [classpath(SUITE, *dists, wasm=not frontend), jspecify]
    if not frontend:
        if CHECK_NODE:
            cp.append(classpath(NODE, "TRUFFLENODE_TEST", wasm=True))
        svm = Path(os.environ["JAVA_HOME"]) / "lib/svm"
        cp.extend(str(svm / jar) for jar in ("svm-shared.jar", "svm-guest-staging.jar", "svm-guest.jar"))
    dest = output / "trufflecheck"
    dest.mkdir(parents=True, exist_ok=True)
    failures = []
    for group, files in groups.items():
        options = flags.copy()
        extra = []
        if group == "language":
            options.append("-XepOpt:Trufflecheck:language.scope=com.oracle.truffle.js,com.oracle.js.parser,com.oracle.truffle.trufflenode")
        else:
            options.append("-XepOpt:NullAway:HandleTestAssertionLibraries=true")
            options.append("-XepOpt:NullAway:CustomInitializerAnnotations=org.openjdk.jmh.annotations.Setup")
        if group == "standalone":
            # Java's unnamed package cannot have an annotated package declaration.
            options.append("-XepOpt:NullAway:AnnotatedPackages=" + ",".join(p.stem for p in files))
        else:
            options.append("-XepOpt:NullAway:OnlyNullMarked=true")
        if group == "demo":
            extra = ["--module-path", classpath(SUITE, "POLYGLOT", "JSPECIFY"), "--add-reads", "com.mycompany.app=ALL-UNNAMED"]
        with tempfile.TemporaryDirectory(dir=dest) as tmp:
            argfile = Path(tmp) / "sources"
            argfile.write_text("".join(f'"{p.relative_to(REPO).as_posix()}"\n' for p in files))
            command = [
                "javac", "-J-Duser.language=en", "-J-Duser.country=US", "-J-Xmx10g", "-J-XX:TieredStopAtLevel=1",
                *(f"-J--add-exports=jdk.compiler/com.sun.tools.javac.{part}=ALL-UNNAMED" for part in exports),
                *(f"-J--add-opens=jdk.compiler/com.sun.tools.javac.{part}=ALL-UNNAMED" for part in ("code", "comp")),
                "-XDcompilePolicy=simple", "--should-stop=ifError=FLOW", "-proc:none", "-Xmaxerrs", "50000",
                "-processorpath", os.pathsep.join(map(str, plugins)), "-Xplugin:ErrorProne " + " ".join(options),
                "-cp", os.pathsep.join(cp), "-d", tmp, *extra, "@" + str(argfile),
            ]
            run = subprocess.run(command, cwd=REPO, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        log = dest / (group + ".log")
        log.write_text(run.stdout)
        if run.returncode:
            print(run.stdout, file=sys.stderr)
            failures.append(str(log))
        else:
            print(f"PASS {group} ({len(files)} sources)", flush=True)
    if failures:
        sys.exit("Analysis failed. See " + ", ".join(failures))
    print(f"PASS trufflecheck 0.2.0 ({len(rules)} rules) and NullAway 0.14.4 (JSpecify), no findings")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--frontend", action="store_true", help="Check just the TypeScript adapter, parser and engine")
    parser.add_argument("--build", action="store_true", help="Build the required mx distributions before analysis")
    args = parser.parse_args()
    if not os.getenv("MX_ALT_OUTPUT_ROOT") or not os.getenv("JAVA_HOME"):
        sys.exit("Set JAVA_HOME and MX_ALT_OUTPUT_ROOT for the mx build")
    root = Path(os.environ["MX_ALT_OUTPUT_ROOT"]).resolve()
    default_cache = Path("/build/caches") if Path("/build/caches").is_dir() else Path(os.getenv("XDG_CACHE_HOME", Path.home() / ".cache"))
    cache = Path(os.getenv("TRUFFLECHECK_CACHE", default_cache / "trufflecheck"))
    if args.build:
        build(args.frontend)
    analyze(root, cache, args.frontend)
