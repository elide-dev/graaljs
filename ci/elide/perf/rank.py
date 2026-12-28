"""Rank JS families using saved testsuite comparisons. No workloads are executed."""

import argparse
from collections import defaultdict
from dataclasses import dataclass, field
import gzip
import json
import math
from pathlib import Path
from statistics import median


SUITES = ("test262", "node-api")
HOSTS = ("elide", "node", "bun")


def latest_matrix(root):
    for summary in sorted(root.glob("*/summary.json"), key=lambda p: p.stat().st_mtime_ns, reverse=True):
        try:
            suites = json.loads(summary.read_text(encoding="utf-8"))["suites"]
            plans = {s["plan"]["suite"]: s["plan"] for s in suites if s["cases"] > 1}
        except (OSError, ValueError, KeyError, TypeError):
            continue  # Ignore unfinished summaries.
        if all(
            name in plans and plans[name].get("hardware")
            and set(HOSTS).issubset(plans[name].get("runtimes", []))
            and not any(plans[name].get(k) for k in ("include", "filter", "benchmark"))
            and (summary.parent / f"{name}.jsonl.gz").is_file()
            for name in SUITES
        ):
            return summary.parent
    raise ValueError(f"No unfiltered JS hardware comparison in {root}. Select a focused run with --run ID.")


def family(suite, case):
    if suite == "node-api":
        return case.rsplit("/", 1)[-1].removeprefix("test-").split("-")[0].split(".")[0]
    parts = case.removeprefix("test/").split("/")[:-1]
    # Keep prototype methods and generated property-escape tests distinct.
    depth = 4 if parts[2:3] == ["prototype"] or parts[3:4] == ["generated"] else 3
    return "/".join(parts[:depth]) or "other"


def measured(outcome):
    if not outcome or outcome.get("status") != "pass" or outcome.get("incomplete"):
        return False
    if outcome.get("counterScope") != "process" or outcome.get("rssScope") != "process":
        return False
    for key in ("instructions", "peakRssBytes", "durationMs"):
        value = outcome.get(key)
        if type(value) not in (int, float) or not math.isfinite(value) or value <= 0:
            return False
    return True


@dataclass
class Group:
    passes: int = 0
    instructions: int = 0
    extra: int = 0
    rss: list = field(default_factory=list)
    wall: list = field(default_factory=list)

    def add(self, hosts):
        elide, node, bun = (host["instructions"] for host in hosts)
        self.passes += 1
        self.instructions += elide
        self.extra += max(0, elide - max(node, bun))
        self.rss.append(tuple(host["peakRssBytes"] / 2**20 for host in hosts))
        self.wall.append(tuple(host["durationMs"] for host in hosts))


def read_groups(directory, suite, group=None):
    groups = defaultdict(Group)
    with gzip.open(directory / f"{suite}.jsonl.gz", "rt", encoding="utf-8") as stream:
        for line in stream:
            row = json.loads(line)
            if row["suite"] != suite:
                continue
            label = family(suite, row["id"])
            if group and label != group:
                continue
            hosts = [row["outcomes"].get(name) for name in HOSTS]
            if all(map(measured, hosts)):
                groups[row["id"] if group else label].add(hosts)
    return groups


def medians(values):
    return " / ".join(f"{median(samples):.2f}" for samples in zip(*values))


def report(suite, groups, args):
    total = sum(g.instructions for g in groups.values())
    passes = sum(g.passes for g in groups.values())
    heading = f"{suite} / {args.group}" if args.group else suite
    print(f"\n## {heading} · {passes:,} matched passes · {total / 1e6:,.1f} M Elide instructions\n")
    print(f"| {'Case' if args.group else 'Family'} | Passes | Elide M instr | Share | Extra M instr "
          "| Median peak RSS (MiB) | Median wall (ms) |")
    print("|---|---:|---:|---:|---:|---:|---:|")
    ranking = sorted(groups, key=lambda name: (-getattr(groups[name], args.sort), name))
    for name in ranking[:args.limit]:
        g = groups[name]
        label = name.replace("|", r"\|")
        print(f"| `{label}` | {g.passes:,} | {g.instructions / 1e6:,.1f} | {g.instructions / total:.1%} "
              f"| {g.extra / 1e6:,.1f} | {medians(g.rss)} | {medians(g.wall)} |")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--testsuite", type=Path, default=Path.home() / "workspace/testsuite")
    parser.add_argument("--run", help="Comparison ID (default latest unfiltered JS hardware matrix)")
    parser.add_argument("--suite", choices=SUITES, help="Limit output to one suite")
    parser.add_argument("--group", help="Show exact cases for a family from the table")
    parser.add_argument("--sort", choices=("instructions", "extra", "passes"), default="instructions")
    parser.add_argument("--limit", type=int, default=10, help="Rows per table (default 10)")
    args = parser.parse_args(argv)
    if args.limit < 1:
        parser.error("--limit must be positive")
    if args.run is not None and (args.run in ("", "..") or Path(args.run).name != args.run):
        parser.error("--run must be a comparison ID")
    root = args.testsuite.expanduser() / ".harness/comparisons"
    try:
        directory = root / args.run if args.run else latest_matrix(root)
        suites = [args.suite] if args.suite else [s for s in SUITES if (directory / f"{s}.jsonl.gz").is_file()]
        tables = {suite: read_groups(directory, suite, args.group) for suite in suites}
    except (OSError, EOFError, ValueError, KeyError) as error:
        parser.error(str(error))
    if not any(tables.values()):
        parser.error(f"No measured three-way passes for this selection in {directory}")
    print(f"# JS comparison `{directory.name}`\n")
    print("Only measured three-way passes are included. Measurements include startup.")
    print("Medians are shown in Elide / Node / Bun order. Instruction totals are in millions.")
    print("Extra instructions sum each case's positive excess over the higher of the two peer counts.")
    for suite, groups in tables.items():
        if groups:
            report(suite, groups, args)


if __name__ == "__main__":
    main()
