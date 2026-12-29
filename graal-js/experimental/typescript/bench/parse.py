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
    flags = ["-Xbatch", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=4",
             "-Xms64m", "-Xmx256m", "-XX:+UseSerialGC", "--enable-native-access=ALL-UNNAMED"]
    cp = os.pathsep.join(map(str, [work, *deps]))
    subprocess.run([bench.java_tool("javac"), "-proc:none", "-cp", cp, "-d", work, HERE / "ParseProbe.java"], check=True)
    for pipe in ("control", "ack"):
        os.mkfifo(work / pipe)
    builds = {"current": current}
    if opts.base:
        builds["base"] = opts.base.resolve()
    variants = [(name, mode) for name in builds for mode in opts.modes]
    report = dict(flags=flags, bci=opts.bci, batch=opts.batch, rounds=opts.rounds, samples=[],
                  builds={name: [bench.identity(path / filename) for filename in
                                 ("frontend.jar", "graaljs.jar", native.name)] for name, path in builds.items()})
    print("| Input | Build | Mode | µs/parse | Instructions/parse | JVM peak MiB | Java bytes/parse |")
    print("|---|---|---|---:|---:|---:|---:|")
    for source in opts.files:
        samples = []
        for trial in range(opts.rounds):
            shift = trial % len(variants)
            for name, mode in variants[shift:] + variants[:shift]:
                root = builds[name]
                jars = os.pathsep.join([cp, str(root / "frontend.jar"), str(root / "graaljs.jar")])
                cmd = [bench.java_tool("java"), *flags, f"-Djava.library.path={root}", "-cp", jars, "ParseProbe", mode]
                row = bench.measure(cmd, source, opts, work)
                samples.append(dict(source=str(source), trial=trial, build=name, mode=mode, **row))
        if len({r["checksum"] for r in samples}) != 1:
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
    parser.add_argument("--modes", nargs="+", choices=["typed", "strip", "direct"], default=["typed", "direct"])
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--batch", type=int, default=2000)
    parser.add_argument("--bci", action="store_true")
    parser.add_argument("--json", type=Path)
    artifact = parser.add_mutually_exclusive_group()
    artifact.add_argument("--snapshot", type=Path, help="save the current release build and exit")
    artifact.add_argument("--base", type=Path, help="also measure a saved release build")
    parser.set_defaults(jit=False, cold=False)
    opts = parser.parse_args()
    if opts.rounds < 1 or opts.batch < 1 or (not opts.files and not opts.snapshot):
        parser.error("Supply input files and positive trial and batch sizes")
    if opts.json and opts.json.resolve() in {source.resolve() for source in opts.files}:
        parser.error("Choose a JSON destination other than the input files")
    if len(opts.modes) != len(set(opts.modes)):
        parser.error("Specify each mode at most once")
    with tempfile.TemporaryDirectory(prefix="graaljs-ts-perf-") as directory:
        run(opts, Path(directory))


if __name__ == "__main__":
    main()
