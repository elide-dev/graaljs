#!/usr/bin/env python3
"""Measure uncached TypeScript parsing on Linux using the repository's perf runner."""

import argparse
import json
import os
from pathlib import Path
import shutil
import statistics
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
sys.dont_write_bytecode = True
sys.path.insert(0, str(HERE.parents[3] / "ci/elide/perf"))
import bench


def snapshot(target, language, classes, native):
    target.mkdir(parents=True, exist_ok=False)
    subprocess.run([bench.java_tool("jar"), "--create", "--file", target / "frontend.jar",
                    "-C", classes, "com", "-C", classes, "META-INF"], check=True)
    shutil.copyfile(native, target / native.name)
    shutil.copyfile(language, target / "graaljs.jar")


def run(opts, work):
    language, deps = bench.classpath()
    classes = Path(os.environ["MX_ALT_OUTPUT_ROOT"]) / "ts"
    cargo = Path(os.environ.get("CARGO_TARGET_DIR", classes.parent / "ts-native"))
    native = cargo / "x86_64-unknown-linux-gnu/release/libgraaljs_typescript.so"
    if opts.snapshot:
        snapshot(opts.snapshot, language, classes, native)
        return
    current = work / "current"
    snapshot(current, language, classes, native)
    flags = ["-Xbatch", "-XX:ActiveProcessorCount=4", "-Xms64m", "-Xmx256m", "--enable-native-access=ALL-UNNAMED"]
    flags.append(f"-Dts.bench.warmup={opts.warmup}")
    allocator = None
    if opts.jit:
        allocator = Path(subprocess.check_output([HERE / "mimalloc.sh"], text=True).strip())
        flags += ["-XX:+UseShenandoahGC", "-XX:+UseCompactObjectHeaders", "-Dts.bench.virtual=true",
                  "-Dpolyglot.engine.BackgroundCompilation=false", "-Dpolyglot.engine.CompilationFailureAction=Throw"]
    else:
        flags += ["-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC"]
    cp = os.pathsep.join(map(str, [work, *deps]))
    subprocess.run([bench.java_tool("javac"), "-proc:none", "-cp", cp, "-d", work, HERE / "ParseProbe.java"], check=True)
    for pipe in ("control", "ack"):
        os.mkfifo(work / pipe)
    builds = {"current": current}
    if opts.base:
        builds["base"] = opts.base.resolve()
    controls = {}
    if opts.smoke:
        from elide import fixtures
        for source, javascript in fixtures(opts.smoke):
            if opts.json and opts.json.resolve() == source.resolve():
                raise ValueError("Choose a JSON destination other than the smoke fixtures")
            control = work / (source.stem + ".mjs")
            control.write_text(javascript, encoding="utf-8")
            controls[source] = control
    variants = [(name, mode) for name in builds for mode in (["module", "js"] if controls else opts.modes)]
    report = dict(flags=flags, jit=opts.jit, allocator=bench.identity(allocator) if allocator else None,
                  base_mime=opts.base_mime, bci=opts.bci, batch=opts.batch, warmup=opts.warmup, rounds=opts.rounds, samples=[],
                  builds={name: [bench.identity(path / filename) for filename in
                                 ("frontend.jar", "graaljs.jar", native.name)] for name, path in builds.items()})
    print("| Input | Build | Mode | µs/parse | Instructions/parse | JVM peak MiB | Java bytes/parse |")
    print("|---|---|---|---:|---:|---:|---:|")
    for source in controls or opts.files:
        samples = []
        for trial in range(opts.rounds):
            shift = trial % len(variants)
            for name, mode in variants[shift:] + variants[:shift]:
                root = builds[name]
                jars = os.pathsep.join([cp, str(root / "frontend.jar"), str(root / "graaljs.jar")])
                properties = [f"-Djava.library.path={root}"]
                if name == "base" and opts.base_mime:
                    properties.append(f"-Dts.bench.mime={opts.base_mime}")
                cmd = [bench.java_tool("java"), *flags, *properties, "-cp", jars, "ParseProbe", mode]
                if allocator:
                    cmd = ["env", f"LD_PRELOAD={allocator}", *cmd]
                compilation = work / "compilation-ms"
                compilation.unlink(missing_ok=True)
                row = bench.measure(cmd, controls[source] if mode == "js" else source, opts, work)
                timing, counting = map(int, compilation.read_text().split())
                row.update(timing_compilation_ms=timing, counting_compilation_ms=counting)
                samples.append(dict(source=str(source), trial=trial, build=name, mode=mode, **row))
        if any(len({r["checksum"] for r in samples if (r["mode"] == "js") == js}) > 1 for js in (True, False)):
            raise ValueError(f"Input changed during measurement: {source}")
        report["samples"].extend(samples)
        for name, mode in variants:
            group = [r for r in samples if r["build"] == name and r["mode"] == mode]
            ns, insn, allocated = (statistics.median(r[key] for r in group) / opts.batch
                                   for key in ("ns", "instructions", "allocated"))
            rss = statistics.median(r["peak_kib"] for r in group) / 1024
            print(f"| {source} | {name} | {mode} | {ns/1000:.2f} | {insn:,.0f} | {rss:.2f} | {allocated:,.0f} |", flush=True)
        if opts.json:
            opts.json.write_text(json.dumps(report, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", type=Path, nargs="*")
    parser.add_argument("--modes", nargs="+", choices=["typed", "strip", "oxc"], default=["typed", "oxc"])
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--warmup", type=int, default=2, help="untimed batches before measurement")
    parser.add_argument("--batch", type=int, default=2000)
    parser.add_argument("--bci", action="store_true")
    parser.add_argument("--json", type=Path)
    artifact = parser.add_mutually_exclusive_group()
    artifact.add_argument("--snapshot", type=Path, help="save the current release build and exit")
    artifact.add_argument("--base", type=Path, help="also measure a saved release build")
    parser.add_argument("--jit", action="store_true", help="tiered JVM, guest JIT enabled, Shenandoah, mimalloc, virtual thread")
    parser.add_argument("--base-mime", help="explicit MIME for a historical --base snapshot with --modes oxc")
    parser.add_argument("--smoke", type=Path, help="WHIPLASH-main checkout for the same TS and JS inputs as elide.py")
    parser.set_defaults(cold=False)
    opts = parser.parse_args()
    if opts.base_mime and (not opts.base or opts.modes != ["oxc"] or opts.smoke):
        parser.error("--base-mime requires --base and --modes oxc without --smoke")
    if opts.smoke and (opts.files or opts.snapshot):
        parser.error("Use --smoke without files or --snapshot")
    if opts.warmup < 0 or opts.rounds < 1 or opts.batch < 1 or (not opts.files and not opts.snapshot and not opts.smoke):
        parser.error("Supply input files and positive trial and batch sizes")
    if opts.json and opts.json.resolve() in {source.resolve() for source in opts.files}:
        parser.error("Choose a JSON destination other than the input files")
    if len(opts.modes) != len(set(opts.modes)):
        parser.error("Specify each mode at most once")
    with tempfile.TemporaryDirectory(prefix="graaljs-ts-perf-") as directory:
        run(opts, Path(directory))


if __name__ == "__main__":
    main()
