"""Compare two GraalJS builds on the same local, self-checking workloads (Linux)."""

import argparse
import hashlib
import json
import os
import platform
from pathlib import Path
import shutil
import statistics
import subprocess
import sys
import tempfile


HERE = Path(__file__).resolve().parent
SUITE = HERE.parents[2] / "graal-js"


def build():
    subprocess.run(["mx", "build", "--dependencies", "GRAALJS,TRUFFLE_RUNTIME"],
                   cwd=SUITE, stdout=sys.stderr, check=True)
    return classpath()


def classpath():
    output = subprocess.check_output(["mx", "classpath", "GRAALJS", "TRUFFLE_RUNTIME"],
                                     cwd=SUITE, text=True)
    jars = [Path(s) for s in output.strip().split(os.pathsep)]
    language, = (p for p in jars if p.name == "graaljs.jar")
    # Keep Truffle, Regex, ICU, etc. identical between the two engines.
    return language, [p for p in jars if p != language]


def java_tool(tool):
    return str(Path(os.environ["JAVA_HOME"]) / "bin" / tool) if os.getenv("JAVA_HOME") else tool


def image_options():
    if platform.machine() not in ("x86_64", "amd64"):
        return ["-O2", "-march=native"]
    flags = ["-O2", "-march=haswell"]
    home = subprocess.check_output([HERE.parent / "bin/native-toolchain"], text=True).strip()
    if home:
        tools = Path(home) / "bin"
        flags.extend(["-H:+UnlockExperimentalVMOptions",
                      f"-H:CCompilerPath={tools / 'x86_64-unknown-linux-gnu-clang'}",
                      f"-H:NativeLinkerOption=--ld-path={tools / 'ld.lld'}",
                      "-H:NativeLinkerOption=-flto=thin",
                      "-H:NativeLinkerOption=-Wl,--fat-lto-objects",
                      "-H:-UnlockExperimentalVMOptions"])
    return flags


def compile_probe(directory, jars):
    cp = os.pathsep.join(map(str, [directory, *jars]))
    subprocess.run([java_tool("javac"), "-J-XX:TieredStopAtLevel=1", "-proc:none", "-cp", cp, "-d", directory, HERE / "Probe.java"],
                   check=True)
    return cp


def parse_metrics(counters, stdout, peak_kib, cold):
    metrics = {}
    for line in counters.splitlines():
        parts = line.split(",")
        if len(parts) >= 3 and parts[2] in ("instructions:u", "duration_time"):
            if parts[2] in metrics:
                raise ValueError(f"Duplicate counter: {parts[2]}")
            if not parts[0].isdigit():
                raise ValueError(f"perf counter unavailable: {line}")
            # perf scales multiplexed counters. Reject partial coverage even when it reports a count.
            if parts[2] == "instructions:u" and (len(parts) < 5 or float(parts[4]) != 100):
                raise ValueError(f"Missing or partial perf counter coverage: {line}")
            metrics[parts[2]] = int(parts[0])
    if not metrics.get("instructions:u"):
        raise ValueError("No retired user instructions. Check Linux perf event access.")
    result, = (line.split() for line in stdout.splitlines() if line.startswith("RESULT "))
    if len(result) != (2 if cold else 4) or int(peak_kib) <= 0:
        raise ValueError("Invalid probe result or process peak RSS")
    row = dict(checksum=int(result[1]), instructions=metrics["instructions:u"], peak_kib=int(peak_kib))
    if cold:
        row["ns"] = metrics.get("duration_time", 0)
    else:
        row.update(ns=int(result[2]), allocated=int(result[3]))
    if row["ns"] <= 0 or row.get("allocated", 0) < 0:
        raise ValueError("Missing or invalid duration or thread allocation count")
    return row


def measure(command, script, opts, directory):
    counters, peak = directory / "counters", directory / "peak"
    args = [script.resolve(), str(opts.jit).lower(), str(opts.bci).lower()]
    perf = ["perf", "stat", "--no-big-num", "-x,", "-o", counters, "-e", "instructions:u"]
    if opts.cold:
        perf += ["-e", "duration_time"]
    else:
        # Let the probe exclude JVM startup, parsing, warmup and teardown from the counters.
        control, ack = directory / "control", directory / "ack"
        perf += ["-D", "-1", "--control", f"fifo:{control},{ack}"]
        args += [str(opts.batch), control, ack]
    cmd = [*perf, "--", "/usr/bin/time", "-f", "%M", "-o", peak, *command, *args]
    p = subprocess.run(cmd, env={**os.environ, "TZ": "UTC", "LC_ALL": "C"},
                       capture_output=True, text=True)
    if p.returncode:
        raise RuntimeError(f"{script.name}: {p.stderr.strip()}\n{p.stdout.strip()}")
    return parse_metrics(counters.read_text(), p.stdout, peak.read_text(), opts.cold)


def paired_instructions(rows):
    """Relative instruction savings per adjacent pair, independent of execution order."""
    if not rows or len(rows) % 2:
        raise ValueError("Expected complete measurement pairs")
    savings = []
    for index in range(0, len(rows), 2):
        counts = {s["engine"]: s["instructions"] for s in rows[index:index + 2]}
        if counts.keys() != {"base", "candidate"}:
            raise ValueError("Expected a baseline and a candidate per pair")
        savings.append(1 - counts["candidate"] / counts["base"])
    median = statistics.median(savings)
    mad = statistics.median(abs(x - median) for x in savings) if len(savings) > 1 else None
    return dict(median=median, mad=mad)


def summary(name, rows):
    if len({sample["checksum"] for sample in rows}) != 1:
        raise ValueError(f"{name}: inconsistent result across trials or engines")

    def pair(metric, scale):
        return [statistics.median(r[metric] / scale for r in rows if r["engine"] == engine)
                for engine in ("base", "candidate")]

    paired = paired_instructions(rows)
    spread = "—" if paired["mad"] is None else f"{paired['mad'] * 100:.2f} pp"
    before, after = pair("instructions", 1e6)
    rss, new_rss = pair("peak_kib", 1024)
    ms, new_ms = pair("ns", 1e6)
    allocated = "—"
    if "allocated" in rows[0]:
        a, b = pair("allocated", 1024**2)
        allocated = f"{a - b:+.2f}"
    return (f"| {name} | {before:,.2f} → {after:,.2f} | {before-after:+,.2f} ({1-after/before:+.1%}) "
            f"| {rss-new_rss:+.2f} | {ms-new_ms:+.2f} | {allocated} | {paired['median']:+.2%} | {spread} |")


def identity(path):
    with path.open("rb") as data:
        return dict(path=str(path.resolve()), sha256=hashlib.file_digest(data, "sha256").hexdigest())


def overlay(directory, base, deps, sources):
    # Compile the edited units and their generated Truffle nodes against the saved engine.
    # Do not run the aggregating JS factory processor on a partial set of sources.
    output = directory / "patch"
    processors = subprocess.check_output(["mx", "classpath", "TRUFFLE_DSL_PROCESSOR"],
                                         cwd=SUITE, text=True).strip()
    jspecify = subprocess.check_output(["mx", "classpath", "JSPECIFY"], cwd=SUITE, text=True).strip()
    cp = os.pathsep.join(map(str, [base, *deps, jspecify]))
    subprocess.run([java_tool("javac"), "-J-XX:TieredStopAtLevel=1", "-proc:full",
                    "-processorpath", processors, "-cp", cp, "-d", output, *sources], check=True)
    return output


def compare(opts, directory):
    flags = ["-Xmx512m", "-XX:ActiveProcessorCount=4"]
    if opts.jit:
        flags.append(f"-Dpolyglot.engine.BackgroundCompilation={str(opts.background).lower()}")
    if opts.native:
        if not opts.candidate:
            raise ValueError("--native needs two executables. Pass --candidate PATH.")
        engines = [opts.base, opts.candidate]
        commands = [[path.resolve(), *flags] for path in engines]
    else:
        language, deps = classpath() if opts.source or opts.candidate else build()
        engines = [opts.base, opts.base if opts.source else opts.candidate or language]
        cp = compile_probe(directory, deps)
        paths = [cp + os.pathsep + str(path) for path in engines]
        if opts.source:
            patch = overlay(directory, opts.base, deps, opts.source)
            paths[1] = str(patch) + os.pathsep + paths[1]
        commands = [[java_tool("java"), *flags, "--enable-native-access=ALL-UNNAMED", "-Xbatch",
                     "-XX:TieredStopAtLevel=1", "-cp", path, "Probe"] for path in paths]
    if not opts.cold:
        for pipe in ("control", "ack"):
            os.mkfifo(directory / pipe)
    report = {"engines": [identity(p) for p in engines], "cold": opts.cold, "native": opts.native,
              "jit": opts.jit, "background": opts.background, "bci": opts.bci, "batch": 1 if opts.cold else opts.batch, "cases": {}}
    if opts.source:
        report["sources"] = [identity(p) for p in opts.source]
    scope = "fresh process" if opts.cold else f"warm batch of {opts.batch}, calling-thread allocations"
    print(f"{scope}. RSS is the process peak. Positive savings mean less work or memory.\n")
    print("| Workload | Instructions (M) | Saved (M) | Peak RSS saved (MiB) | Time saved (ms) | Allocated MiB saved | Paired instructions saved | MAD |")
    print("|---|---:|---:|---:|---:|---:|---:|---:|")
    for case in opts.cases:
        script = Path(case) if case.endswith(".js") else HERE / "cases" / (case + ".js")
        if not script.is_file():
            raise ValueError(f"No such workload: {script}")
        rows = []
        for i in range(opts.rounds):
            for which in (i % 2, 1 - i % 2):
                row = measure(commands[which], script, opts, directory)
                rows.append(dict(row, round=i + 1, engine=("base", "candidate")[which]))
        report["cases"][case] = {"workload": identity(script), "samples": rows,
                                  "paired_instruction_savings": paired_instructions(rows)}
        print(summary(case, rows), flush=True)
    if opts.json:
        opts.json.write_text(json.dumps(report, indent=2) + "\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    snapshot = actions.add_parser("snapshot", help="build the suite and save its language JAR")
    snapshot.add_argument("output", type=Path)
    image = actions.add_parser("image", help="build a native executable from a saved language JAR")
    image.add_argument("jar", type=Path)
    image.add_argument("output", type=Path)
    run = actions.add_parser("compare", help="compare a saved baseline to local changes")
    run.add_argument("base", type=Path)
    run.add_argument("cases", nargs="+", help="case names or paths to trusted JS workloads")
    candidate = run.add_mutually_exclusive_group()
    candidate.add_argument("--candidate", type=Path, help="override current build with a saved artifact")
    candidate.add_argument("--source", action="append", type=Path,
                           help="screen a Java source file against the base JAR, repeat for more files")
    run.add_argument("--native", action="store_true", help="use executables from the image command")
    run.add_argument("--cold", action="store_true", help="measure a fresh process including startup")
    run.add_argument("--jit", action=argparse.BooleanOptionalAction,
                     help="enable guest compilation (default on for native, off for JVM)")
    run.add_argument("--background", action=argparse.BooleanOptionalAction,
                     help="allow concurrent guest compilation (default on for cold JIT only)")
    run.add_argument("--bci", action="store_true", help="use GraalJS bytecode mode")
    run.add_argument("--rounds", type=int, default=3, help="number of paired fresh processes")
    run.add_argument("--batch", type=int, help="invocations per warm batch (default 12 with JIT, 4 without)")
    run.add_argument("--json", type=Path, help="write all samples and artifact hashes")
    opts = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="graaljs-perf-") as tmp:
        if opts.action == "compare":
            if opts.jit is None:
                opts.jit = opts.native
            if opts.background is None:
                opts.background = opts.jit and opts.cold
            if opts.background and not opts.jit:
                parser.error("background compilation requires --jit")
            if opts.batch is None:
                opts.batch = 12 if opts.jit else 4
            if opts.source and (opts.native or opts.cold):
                parser.error("use full builds to compare startup or native executables")
            if opts.rounds < 1 or opts.batch < 1:
                parser.error("rounds and batch must be positive")
            compare(opts, Path(tmp))
        else:
            if opts.output.exists():
                parser.error("choose a new output path to preserve saved artifacts")
            opts.output.parent.mkdir(parents=True, exist_ok=True)
            language, deps = build()
            if opts.action == "snapshot":
                shutil.copyfile(language, opts.output)
            else:
                cp = compile_probe(Path(tmp), [opts.jar, *deps])
                subprocess.run([java_tool("native-image"), *image_options(), "-cp", cp,
                                "Probe", opts.output.resolve()], check=True)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, RuntimeError, subprocess.CalledProcessError) as exc:
        sys.exit(str(exc))
