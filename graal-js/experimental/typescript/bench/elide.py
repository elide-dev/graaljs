#!/usr/bin/env python3
"""Measure Elide and optionally the GraalJS native guest on matching TypeScript and JavaScript inputs."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import statistics
import subprocess
import tempfile
import time

VERSION = "1.7.0-rc.4+a98daf4"
MISE = Path(os.environ.get("MISE_DATA_DIR", Path.home() / ".local/share/mise"))
BINARY = MISE / "installs/github-elide-dev-elide/1.7.0-rc.4/bin/elide"
FLAGS = ["-Xpolyglot.engine.Compilation=true", "run", "--no-env", "--no-properties"]
# Pin the exact input bytes before applying fixture-specific erasures.
SMOKE = {
    "hello.ts": ("3b0b1a405a5d7ba620dda1d0d8ad024496a934daf7606f05b1b1f853514918ba", "Hello!\n"),
    "docs-discount.ts": ("646a031a57f226a893bdad7d73644fcc2b1cbe35b79e47a9c657bea24c862722", "keyboard: $159.98\n"),
    "sample.mts": ("4d5c04d3e5b14abbc810b12bbe0570dc859533a7787864f4f130e98d504fe2de", "hi  5\n"),
}


def fixtures(root: Path):
    """Yield original Elide smoke-test paths and JavaScript controls without running either."""
    for name, (expected, _) in SMOKE.items():
        path = root / "tools/smoketests" / name
        source = path.read_bytes()
        if hashlib.sha256(source).hexdigest() != expected:
            raise ValueError(f"{path} changed. Review the JS control before benchmarking.")
        js = source.decode("utf-8")
        if name == "docs-discount.ts":
            js = js[js.index("function total"):].replace(": Order", "")
        yield path, js.replace(": number", "").replace(": string", "")


def identity(path):
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return {"path": str(path), "sha256": digest, "bytes": path.stat().st_size}


def guest(command, expected, env, work):
    # wait4 reports the peak of this process alone. Bound output to a regular file so
    # error diagnostics cannot fill a pipe while the parent is waiting.
    with tempfile.TemporaryFile(dir=work) as output:
        start = time.perf_counter_ns()
        with subprocess.Popen(command, cwd=work, env=env, stdin=subprocess.DEVNULL,
                              stdout=output, stderr=subprocess.STDOUT) as process:
            _, status, usage = os.wait4(process.pid, 0)
            elapsed = time.perf_counter_ns() - start
            process.returncode = os.waitstatus_to_exitcode(status)
        output.seek(0)
        actual = output.read()
    if process.returncode or actual != expected.encode():
        raise RuntimeError(f"{command}: exit {process.returncode}, output {actual!r}, expected {expected!r}")
    return {"wall_ns": elapsed, "peak_kib": usage.ru_maxrss}


def instructions(perf, command, expected, env, work):
    stats = work / "perf.csv"
    guest([perf, "stat", "-o", stats, "--no-big-num", "-x", ";", "-e", "instructions:u", "--", *command],
          expected, env, work)
    for line in stats.read_text().splitlines():
        fields = line.split(";")
        if len(fields) >= 5 and fields[2] == "instructions:u":
            if fields[0].isdigit() and int(fields[0]) > 0 and float(fields[4]) == 100:
                return int(fields[0])
            raise ValueError(f"Incomplete or multiplexed perf counter: {line}")
    raise ValueError(f"No instructions:u count: {stats.read_text()}")


def profile(perf, directory, command, expected, env, work, index):
    # Never use profile processes for medians. Preserve raw stacks even on stripped releases.
    data = directory / f"{command[-1]}.{index}.data"
    guest([perf, "record", "-q", "-N", "-o", data, "-e", "instructions:u", "-c", "25000",
           "--call-graph", "dwarf,4096", "--", *command], expected, env, work)
    report = subprocess.check_output([perf, "report", "-i", data, "--stdio", "-g", "none", "--no-children",
                                      "--sort", "dso", "-n", "--field-separator", "|"], cwd=work, env=env, text=True)
    counts = {}
    for line in report.splitlines():
        fields = line.split("|")
        if len(fields) >= 3 and fields[1].strip().isdigit():
            counts[fields[2].strip()] = int(fields[1])
    if not counts:
        raise ValueError(f"No samples in {data}")
    return {"profile": str(data), "self_samples_by_dso": counts}


def summarize(samples):
    print("| Fixture | Input | Instructions | Wall ms | Peak MiB |")
    print("|---|---|---:|---:|---:|")
    result = {}
    for name in SMOKE:
        result[name] = {}
        for kind in ("js", "ts"):
            group = [row for row in samples if row["fixture"] == name and row["kind"] == kind]
            row = {key: statistics.median(item[key] for item in group)
                   for key in ("instructions", "wall_ns", "peak_kib")}
            result[name][kind] = row
            print(f"| {name} | {kind.upper()} | {row['instructions']:,.0f} | "
                  f"{row['wall_ns'] / 1e6:.3f} | {row['peak_kib'] / 1024:.2f} |")
    return result


def run(args, work):
    binary = args.elide.resolve()
    perf = Path(shutil.which("perf") or "perf").resolve(strict=True)
    env = dict(os.environ, LC_ALL="C", NO_COLOR="1", ELIDE_NATIVE_VTHREADS="true", DEBUGINFOD_URLS="")
    version = subprocess.check_output([binary, "--version"], cwd=work, env=env, text=True).strip()
    if version != VERSION:
        raise ValueError(f"Expected {VERSION}, got {version}")
    info = subprocess.check_output([binary, "info", "--no-env", "--no-properties"], cwd=work, env=env, text=True)
    if "native vthreads" not in info:
        raise ValueError(f"Native virtual threads unavailable: {info}")
    report = {
        "started": datetime.now(timezone.utc).isoformat(), "platform": platform.platform(),
        "cpu": next((s.split(":", 1)[1].strip() for s in Path("/proc/cpuinfo").read_text().splitlines()
                     if s.startswith("model name")), platform.processor()),
        "affinity": sorted(os.sched_getaffinity(0)), "rounds": args.rounds,
        "binary": identity(binary), "version": version, "info": info, "flags": FLAGS,
        "perf": identity(perf), "perf_version": subprocess.check_output([perf, "--version"], text=True).strip(),
        "environment": {key: env[key] for key in ("LC_ALL", "NO_COLOR", "ELIDE_NATIVE_VTHREADS", "DEBUGINFOD_URLS")},
        "method": "Fresh CLI processes. perf stat instructions:u measured separately from spawn-to-exit wall and wait4 peak RSS.",
        "inputs": {}, "samples": [],
    }
    engines = {"elide": (binary, FLAGS, env)}
    if args.guest:
        host = args.guest.resolve(strict=True)
        build = Path(os.environ["MX_ALT_OUTPUT_ROOT"])
        cargo = Path(os.environ.get("CARGO_TARGET_DIR", build / "ts-native"))
        lib = cargo / "x86_64-unknown-linux-gnu/release/libgraaljs_typescript.so"
        allocator = Path(subprocess.check_output([Path(__file__).resolve().with_name("mimalloc.sh")], text=True).strip())
        host_env = dict(env, LD_PRELOAD=str(allocator), LD_LIBRARY_PATH=str(lib.parent))
        engines["graaljs"] = (host, [], host_env)
        report["guest"] = {"binary": identity(host), "allocator": identity(allocator), "parser": identity(lib)}
    commands = {}
    for source, control in fixtures(args.root.resolve()):
        name = source.name
        if source.resolve() == args.json.resolve():
            raise ValueError("Choose a JSON destination other than the smoke fixtures")
        ts = work / name
        # rc.4's TypeScriptPrecompiledLoader treats both .ts and .mts entries as ES modules.
        js = ts.with_suffix(".mjs")
        shutil.copyfile(source, ts)
        js.write_text(control, encoding="utf-8")
        expected_hash, expected = SMOKE[name]
        if identity(ts)["sha256"] != expected_hash:
            raise ValueError(f"Input changed during setup: {source}")
        report["inputs"][name] = {
            "ts": {**identity(ts), "path": str(source)}, "js": {**identity(js), "path": js.name}, "stdout": expected,
        }
        commands[name] = {}
        for engine, (executable, flags, environment) in engines.items():
            for kind, path in (("js", js), ("ts", ts)):
                cmd = [executable, *flags, path.name]
                commands[name][engine, kind] = cmd
                guest(cmd, expected, environment, work)  # Untimed parity check and warm filesystem.

    names = list(commands)
    for trial in range(args.rounds):
        shift = trial % len(names)
        for name in names[shift:] + names[:shift]:
            expected = SMOKE[name][1]
            variants = list(commands[name])
            start = trial % len(variants)
            rows = []
            for engine, kind in variants[start:] + variants[:start]:
                row = guest(commands[name][engine, kind], expected, engines[engine][2], work)
                rows.append({"trial": trial, "fixture": name, "engine": engine, "kind": kind, **row})
            for row in rows:
                engine = row["engine"]
                cmd = commands[name][engine, row["kind"]]
                row["instructions"] = instructions(perf, cmd, expected, engines[engine][2], work)
            report["samples"].extend(rows)
    for engine in engines:
        print(f"\n{engine}\n")
        summary = summarize([s for s in report["samples"] if s["engine"] == engine])
        target = report if engine == "elide" else report["guest"]
        target["medians"] = summary
    if args.guest:
        print("\n| TS overhead relative to JS | Elide instructions | GraalJS instructions | Elide wall ms | GraalJS wall ms | Elide RSS MiB | GraalJS RSS MiB |")
        print("|---|---:|---:|---:|---:|---:|---:|")
        for name in names:
            cells = []
            for metric, divisor, digits in [("instructions", 1, 0), ("wall_ns", 1e6, 3), ("peak_kib", 1024, 2)]:
                for target in (report, report["guest"]):
                    pair = target["medians"][name]
                    delta = (pair["ts"][metric] - pair["js"][metric]) / divisor
                    cells.append(f"{delta:+,.{digits}f}")
            print(f"| {name} | " + " | ".join(cells) + " |")
    if args.profile_dir:
        directory = args.profile_dir.resolve()
        directory.mkdir(parents=True, exist_ok=False)
        name = "docs-discount.ts"
        report["profiles"] = []
        for engine in engines:
            target = directory / engine
            target.mkdir()
            for index in range(5):
                for kind in ("js", "ts"):
                    cmd = commands[name][engine, kind]
                    report["profiles"].append(profile(perf, target, cmd, SMOKE[name][1], engines[engine][2], work, index))
    report["finished"] = datetime.now(timezone.utc).isoformat()
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path.home() / "workspace/labs/WHIPLASH-main")
    parser.add_argument("--guest", type=Path, help="also benchmark svm/guest.sh output oxc-guest.bin")
    parser.add_argument("--elide", type=Path, default=BINARY)
    parser.add_argument("--rounds", type=int, default=21)
    parser.add_argument("--json", type=Path, required=True)
    parser.add_argument("--profile-dir", type=Path, help="new directory for a separate docs-discount call-stack capture")
    args = parser.parse_args()
    if args.rounds < 1:
        parser.error("Use positive rounds")
    with tempfile.TemporaryDirectory(prefix="graaljs-elide-") as directory:
        report = run(args, Path(directory))
    args.json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
