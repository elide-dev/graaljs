"""Small synthetic comparisons for the offline JS ranking command."""

from contextlib import redirect_stdout
import gzip
import io
import json
import os
from pathlib import Path
import tempfile
import unittest

if __package__:
    from . import rank
else:
    import rank


def case(name, counts):
    hosts = {}
    for host, count in zip(rank.HOSTS, counts):
        hosts[host] = dict(status="pass", instructions=count * 10**6, peakRssBytes=count * 2**20,
                           durationMs=count / 2, rssScope="process", counterScope="process")
    return dict(suite="test262", id=f"test/built-ins/String/prototype/repeat/{name}.js default", outcomes=hosts)


class RankTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name)
        self.data = self.root / ".harness/comparisons/full"
        self.data.mkdir(parents=True)

    def test_skip_newer_focused_runs(self):
        for i, selector in enumerate(({}, {"filter": ["String"]}, {"include": "one.js"})):
            directory = self.data if not i else self.data.parent / str(i)
            directory.mkdir(exist_ok=True)
            entries = []
            for suite in rank.SUITES:
                plan = dict(suite=suite, runtimes=rank.HOSTS, hardware=True, **selector)
                entries.append(dict(plan=plan, cases=10))
                (directory / f"{suite}.jsonl.gz").touch()
            summary = directory / "summary.json"
            summary.write_text(json.dumps(dict(suites=entries)), encoding="utf-8")
            os.utime(summary, (i, i))
        self.assertEqual(rank.latest_matrix(self.data.parent), self.data)

    def test_matched_process_measurements(self):
        rows = [case("first", (10, 2, 4)), case("second", (2, 5, 1))]
        for bad in (None, {"status": "fail"}, {"incomplete": True}, {"instructions": 0}, {"rssScope": "shared"}, {"durationMs": None}):
            row = case("invalid", (100, 1, 1))
            row["outcomes"]["bun"] = dict(row["outcomes"]["bun"], **bad) if bad else None
            rows.append(row)
        with gzip.open(self.data / "test262.jsonl.gz", "wt", encoding="utf-8") as stream:
            for row in rows:
                print(json.dumps(row), file=stream)

        args = ["--testsuite", str(self.root), "--run", "full"]
        family = "built-ins/String/prototype/repeat"
        with redirect_stdout(io.StringIO()) as output:
            rank.main(args)
        expected = f"`{family}` | 2 | 12.0 | 100.0% | 6.0 | 6.00 / 3.50 / 2.50 | 3.00 / 1.75 / 1.25"
        self.assertIn(expected, output.getvalue())
        with redirect_stdout(io.StringIO()) as output:
            rank.main(args + ["--group", family, "--sort", "extra", "--limit", "1"])
        self.assertIn(rows[0]["id"], output.getvalue())
        self.assertNotIn(rows[1]["id"], output.getvalue())
        self.assertEqual(rank.family("node-api", "test/parallel/test-fs-open.js"), "fs")


if __name__ == "__main__":
    unittest.main()
