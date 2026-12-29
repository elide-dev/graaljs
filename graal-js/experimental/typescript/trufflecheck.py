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
PARSER_IR = Path("../../src/com.oracle.js.parser/src/com/oracle/js/parser/ir")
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

# Verified separately against the unmodified property caches at 4f62a908c5e.
# Compare exact source lines as well as counts, including repeated expressions.
ACCESS = ENGINE.parents[1] / "nodes/access"
GET = ACCESS / "PropertyGetNode.java"
HAS = ACCESS / "HasPropertyCacheNode.java"
BASELINE.update({
    (HAS, "TruffleChildWriteWithoutInsert", 'this.cacheNode = cache;'): 1,
    (HAS, "TruffleChildWriteWithoutInsert", 'this.next = next;'): 1,
    (HAS, "TruffleDeprecatedApi", 'ExportResolution.Resolved exportResolution = (ExportResolution.Resolved) property.getLocation().get(store, receiverCheck.getShape());'): 2,
    (HAS, "TruffleDeprecatedApi", 'guard = shape.check(jsobj);'): 1,
    (HAS, "TruffleMutableNodeField", 'private boolean propertyAssumptionCheckEnabled = true;'): 1,
    (GET, "TruffleChildWriteWithoutInsert", 'this.cacheNode = cache;'): 1,
    (GET, "TruffleChildWriteWithoutInsert", 'this.next = next;'): 1,
    (GET, "TruffleDeprecatedApi", 'Accessor accessor = (Accessor) property.getLocation().get(store, guard);'): 1,
    (GET, "TruffleDeprecatedApi", 'Accessor accessor = (Accessor) property.getLocation().get(store, null);'): 1,
    (GET, "TruffleDeprecatedApi", 'ExportResolution.Resolved exportResolution = (ExportResolution.Resolved) property.getLocation().get(store, guard);'): 2,
    (GET, "TruffleDeprecatedApi", 'Object value = location.get(store, guard);'): 1,
    (GET, "TruffleDeprecatedApi", 'guard = shape.check(jsobj);'): 4,
    (GET, "TruffleDeprecatedApi", 'if (property.getLocation() instanceof com.oracle.truffle.api.object.IntLocation) {'): 3,
    (GET, "TruffleDeprecatedApi", 'private final com.oracle.truffle.api.object.DoubleLocation location;'): 2,
    (GET, "TruffleDeprecatedApi", 'private final com.oracle.truffle.api.object.IntLocation location;'): 2,
    (GET, "TruffleDeprecatedApi", 'return (Accessor) location.get(store, guard);'): 1,
    (GET, "TruffleDeprecatedApi", 'return location.get(store, guard);'): 2,
    (GET, "TruffleDeprecatedApi", 'return location.getDouble(receiverCheck.getStore(thisObj), guard);'): 2,
    (GET, "TruffleDeprecatedApi", 'return location.getInt(receiverCheck.getStore(thisObj), guard);'): 2,
    (GET, "TruffleDeprecatedApi", 'this.location = (com.oracle.truffle.api.object.DoubleLocation) property.getLocation();'): 2,
    (GET, "TruffleDeprecatedApi", 'this.location = (com.oracle.truffle.api.object.IntLocation) property.getLocation();'): 2,
    (GET, "TruffleDeprecatedApi", '} else if (property.getLocation() instanceof com.oracle.truffle.api.object.DoubleLocation) {'): 3,
    (GET, "TruffleLegacyProfile", 'private final BranchProfile fallbackBranch = BranchProfile.create();'): 1,
    (GET, "TruffleLegacyProfile", 'private final BranchProfile nullOrUndefinedBranch = BranchProfile.create();'): 1,
    (GET, "TruffleMissingBoundary", 'return super.debugString() + "(expectedObj=" + getExpectedObject() + ")";'): 1,
    (GET, "TruffleMutableNodeField", 'private boolean propertyAssumptionCheckEnabled = true;'): 1,
    (GET, "TruffleUncachedOnFastPath", 'Object value = Objects.requireNonNull(DynamicObject.GetNode.getUncached().execute(store, key, null));'): 1,
    (GET, "TruffleUncachedOnFastPath", 'double doubleValue = DynamicObject.GetNode.getUncached().executeDouble(store, key, null);'): 1,
    (GET, "TruffleUncachedOnFastPath", 'int intValue = DynamicObject.GetNode.getUncached().executeInt(store, key, null);'): 1,
})

# The pre-change sources at 865836b3a9d produced the same diagnostics.
# Track the engine review in elide-dev/graaljs#171. No parameter guards or metadata code is exempt.
JS = ENGINE.parents[1]
ARGUMENTS = JS / "nodes/arguments/AccessIndexedArgumentNode.java"
CLASS_DEFINITION = JS / "nodes/function/ClassDefinitionNode.java"
APPLY_CLASS = JS / "decorators/ApplyDecoratorsToClassDefinitionNode.java"
ROOT_NODE = JS / "nodes/bytecode/JSBytecodeRootNode.java"
REALM = JS / "runtime/JSRealm.java"
BCI_TRANSLATOR = PARSER / "BytecodeTranslator.java"
AST_TRANSLATOR = PARSER / "GraalJSTranslator.java"
PARAMETERS_AND_DECORATORS = [
    ARGUMENTS, JS / "nodes/unary/TypeHintNode.java", CLASS_DEFINITION, APPLY_CLASS, ROOT_NODE, REALM, BCI_TRANSLATOR, AST_TRANSLATOR,
    PARSER / "BytecodeFactory.java", PARSER / "BytecodeSnapshot.java", JS / "nodes/NodeFactory.java",
    JS / "runtime/Symbol.java", JS / "runtime/Strings.java", JS / "decorators/ApplyDecoratorsToElementDefinition.java",
    JS / "decorators/CreateDecoratorContextObjectNode.java", JS / "decorators/CreateDecoratorMetadataNode.java",
]
BASELINE.update({
    (CLASS_DEFINITION, "TruffleChildWriteWithoutInsert", 'this.staticElementsNode = initializeStaticElements = insert(InitializeInstanceElementsNode.create(context));'): 1,
    (APPLY_CLASS, "TruffleChildrenLoop", 'for (Object decorator : decorators) {'): 1,
    (REALM, "TruffleStaticContextState", 'private static final ThreadLocal<RealmSources> INITIAL_SOURCES = new ThreadLocal<>();'): 1,
    (REALM, "TruffleDeprecatedApi", 'this.contextOptions = JSContextOptions.fromOptionValues(env.getSandboxPolicy(), env.getOptions());'): 1,
    (REALM, "TruffleRestrictedApi", 'System.out.println("SetupGlobals: " + (System.nanoTime() - time) / 1000000);'): 1,
    (REALM, "TruffleDeprecatedApi", 'getContextOptions().setOptionValues(newEnv.getSandboxPolicy(), newEnv.getOptions());'): 1,
    (REALM, "TruffleDeprecatedApi", 'getContext().patchLanguageAndParserOptions(JSLanguageOptions.fromContextOptions(newEnv.getSandboxPolicy(), contextOptions));'): 1,
    (REALM, "TruffleHostInterop", 'public static Context createContextWithClock(Context.Builder builder, JSClock clock) {'): 2,
    (REALM, "TruffleHostInterop", 'public static Context createContextWithClock(Context.Builder builder, JSClock clock, LongSupplier randomSeeds) {'): 2,
    (REALM, "TruffleHostInterop", 'Context context = builder.build();'): 1,
    (ROOT_NODE, "TruffleCompilationFinalWrite", 'this.functionData = functionData;'): 1,
    (ROOT_NODE, "TruffleCompilationFinalWrite", 'this.internalFunctionName = internalFunctionName;'): 1,
    (ROOT_NODE, "TruffleCompilationFinalWrite", 'this.activeScriptOrModule = activeScriptOrModule;'): 1,
    (ROOT_NODE, "TruffleMissingBoundary", 'if (!materializedTags.isEmpty()) {'): 1,
    (ROOT_NODE, "TruffleChildrenLoop", 'for (int slot = begin; slot < end; slot++) {'): 1,
    (ROOT_NODE, "TruffleChildrenLoop", 'for (int i = 1; i < level; i++) {'): 1,
    (ROOT_NODE, "TruffleUncachedOnFastPath", 'return moduleRecord.getFunctionData().getConstructNewTarget().call(moduleRecord.getContinuationFrame(), promiseCapability);'): 1,
    (ROOT_NODE, "TruffleMissingBoundary", 'if (isAbstractProf.profile(node, Modifier.isAbstract(javaType.getModifiers()) && !javaType.isArray())) {'): 1,
    (BCI_TRANSLATOR, "TruffleSystemPropertyOption", 'private static final boolean DumpBytecode = Boolean.getBoolean("truffle.js.dump");'): 1,
    (BCI_TRANSLATOR, "TruffleRestrictedApi", 'System.out.print(functionExpr);'): 2,
    (BCI_TRANSLATOR, "TruffleRestrictedApi", 'System.out.println(functionRootNode.dump());'): 1,
    (BCI_TRANSLATOR, "TruffleRestrictedApi", 'System.out.printf(new PrintVisitor(functionNode).toString());'): 1,
    (AST_TRANSLATOR, "TruffleStaticContextState", 'private static final JavaScriptNode ANY_JAVA_SCRIPT_NODE = new JavaScriptNode() {'): 1,
    (AST_TRANSLATOR, "TruffleRestrictedApi", 'NodeUtil.printCompactTree(System.out, functionRoot);'): 1,
    (AST_TRANSLATOR, "TruffleRestrictedApi", 'System.out.printf(new PrintVisitor(functionNode).toString());'): 1,
})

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
    analyze(root, cache, [*sources, *PARAMETERS_AND_DECORATORS, ENGINE, BYTECODE, PARSER / "JavaScriptTranslator.java", EVALUATOR, LOADER, LOADER.with_name("JSModuleData.java"),
                          ENGINE.parents[1] / "runtime/builtins/JSModuleNamespace.java",
                          GET, HAS, PARSER_IR / "IdentNode.java", PARSER_IR / "ReturnNode.java", PARSER_IR / "TypeHint.java", PARSER_IR / "Symbol.java",
                          COMMON_JS / "CommonJSRequireBuiltin.java", COMMON_JS / "NpmCompatibleESModuleLoader.java",
                          COMMON_JS / "CommonJSResolveBuiltin.java", COMMON_JS / "GlobalCommonJSRequireBuiltins.java"])
