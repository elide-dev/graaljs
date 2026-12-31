"""Parsing and reporting checks independent of the installed JDK and perf privileges."""

from pathlib import Path
import os
import subprocess
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import bench
else:
    import bench


class NativeImageTest(unittest.TestCase):
    @patch.object(bench.platform, "machine", return_value="x86_64")
    def test_hermetic_probe(self, _machine):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp, "test bundle")
            tools = root / "bin"
            tools.mkdir(parents=True)
            for tool in ("x86_64-unknown-linux-gnu-clang", "x86_64-unknown-linux-gnu-clang++", "ld.lld", "llvm-ar"):
                path = tools / tool
                path.touch(mode=0o755)
            with patch.dict(os.environ, {"ELIDE_TOOLCHAIN_HOME_LOCAL": str(root),
                                         "ELIDE_TOOLCHAIN_HOME": str(Path(tmp, "other"))}):
                options = bench.image_options()
                self.assertIn("-march=haswell", options)
                self.assertIn(f"-H:CCompilerPath={tools / 'x86_64-unknown-linux-gnu-clang'}", options)
                self.assertIn(f"-H:NativeLinkerOption=--ld-path={tools / 'ld.lld'}", options)
                self.assertIn("-H:NativeLinkerOption=-flto=thin", options)
                (tools / "ld.lld").unlink()
                result = subprocess.run([bench.HERE.parent / "bin/native-toolchain"], capture_output=True, text=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("ld.lld", result.stderr)

    @patch.object(bench.platform, "machine", return_value="x86_64")
    def test_standalone_haswell(self, _machine):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"HOME": tmp, "PATH": "/usr/bin:/bin"}, clear=True):
            self.assertEqual(bench.image_options(), ["-O2", "-march=haswell"])

    @patch.object(bench.platform, "machine", return_value="aarch64")
    def test_other_cpu(self, _machine):
        self.assertEqual(bench.image_options(), ["-O2", "-march=native"])


class MeasurementTest(unittest.TestCase):
    def test_warm_and_cold(self):
        counters = "# comment\n10000000,,instructions:u,123,100.0,,\n4000000,ns,duration_time,123,100.0,,"
        cold = bench.parse_metrics(counters, "RESULT 7\n", "2048\n", True)
        self.assertEqual(cold, dict(instructions=10000000, ns=4000000, peak_kib=2048, checksum=7))
        warm = bench.parse_metrics(counters, "RESULT 8 12345 1024\n", "4096", False)
        self.assertEqual(warm, dict(instructions=10000000, ns=12345, peak_kib=4096, checksum=8, allocated=1024))

    def test_unavailable_or_missing_data(self):
        for counts in ("", "<not counted>,,instructions:u", "0,,instructions:u"):
            with self.assertRaises(ValueError):
                bench.parse_metrics(counts, "RESULT 1", "1024", True)
        with self.assertRaises(ValueError):
            bench.parse_metrics("1,,instructions:u", "no result", "1024", True)

    def test_incomplete_or_ambiguous_samples(self):
        instructions = "1,,instructions:u,12,100.00"
        for counters in (instructions, instructions + "\n" + instructions, instructions + "\n0,ns,duration_time"):
            with self.assertRaises(ValueError):
                bench.parse_metrics(counters, "RESULT 1", "1024", True)
        for result in ("RESULT 1 2", "RESULT 1 0 123", "RESULT 1 2 -1"):
            with self.assertRaises(ValueError):
                bench.parse_metrics(instructions, result, "1024", False)

    def test_incomplete_counters(self):
        for fields in ("", ",123,99.98", ",123,0", ",123,NaN"):
            with self.assertRaisesRegex(ValueError, "counter coverage"):
                bench.parse_metrics("1000,,instructions:u" + fields, "RESULT 1 2 3", "1024", False)

    def test_paired_savings(self):
        base = dict(engine="base", instructions=100)
        candidate = dict(engine="candidate", instructions=50)
        rows = [base, candidate, candidate, dict(base, instructions=200), base, dict(candidate, instructions=100)]
        self.assertEqual(bench.paired_instructions(rows), dict(median=0.5, mad=0.25))
        self.assertIsNone(bench.paired_instructions(rows[:2])["mad"])
        for invalid in ([], [base], [base, base]):
            with self.assertRaises(ValueError):
                bench.paired_instructions(invalid)

    def test_saved_and_regressed(self):
        base = dict(engine="base", instructions=10000000, ns=2000000, peak_kib=1024, checksum=42)
        candidate = dict(base, engine="candidate", instructions=4000000, ns=1000000, peak_kib=2048)
        rows = [base, candidate, candidate, base, base, dict(candidate, instructions=13000000)]
        line = bench.summary("case", rows)
        self.assertIn("10.00 → 4.00 | +6.00 (+60.0%) | -1.00 | +1.00 | —", line)
        with self.assertRaisesRegex(ValueError, "inconsistent result"):
            bench.summary("case", [base, dict(candidate, checksum=99)])


if __name__ == "__main__":
    unittest.main()
