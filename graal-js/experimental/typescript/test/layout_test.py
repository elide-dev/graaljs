"""Exercise upgrades against the Cargo-selected Oxc sources without editing their checkout."""

from contextlib import redirect_stdout
from io import StringIO
import os
from pathlib import Path
import re
from runpy import run_path
import tempfile
import unittest
from unittest.mock import patch


LAYOUT = run_path(str(Path(__file__).resolve().parents[1] / "generate-layout.py"))


class LayoutTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with patch.dict(os.environ, TARGET=LAYOUT["TARGET"]):
            cls.oxc = LAYOUT["checkout"]()

    def generate(self, mutate=lambda path, text: text):
        original = Path.read_text

        def source(path, **options):
            return mutate(path, original(path, **options))

        with tempfile.TemporaryDirectory(prefix="graaljs-oxc-") as directory:
            output = Path(directory)
            with patch.object(Path, "read_text", source), redirect_stdout(StringIO()):
                LAYOUT["generate"](self.oxc, output)
            java = (output / "OxcLayout.java").read_text(encoding="utf-8")
            rust = (output / "layout.rs").read_text(encoding="utf-8")
            fingerprint = re.search(r"LAYOUT_ID = (0x[0-9a-f]{16})L;", java)[1]
            self.assertIn(f"LAYOUT_ID: u64 = {fingerprint};", rust)
            return fingerprint, java, rust

    def test_fingerprint_detects_changes_to_pointees(self):
        def replace(path, text):
            if path.name == "js.rs":
                return text.replace("Box<'a, NumericLiteral<'a>>", "Box<'a, StringLiteral<'a>>")
            return text

        baseline = self.generate()
        self.assertEqual(baseline, self.generate())
        changed = self.generate(replace)
        self.assertNotEqual(baseline[0], changed[0])
        # The address is the same size and the Rust discriminant has not moved.
        self.assertEqual(baseline[1].replace(baseline[0], changed[0]), changed[1])

    def test_unrecognized_vector_representation(self):
        def wider(path, text):
            return text.replace("len: u32,", "len: usize,") if path.name == "raw_vec.rs" else text

        with self.assertRaisesRegex(ValueError, "arena Vec"):
            self.generate(wider)

    def test_string_layout(self):
        def changed(path, text):
            return text.replace("ptr: NonNull<u8>,", "ptr: usize,") if path.name == "js_str.rs" else text

        with self.assertRaisesRegex(ValueError, "JSStr layout"):
            self.generate(changed)

    def test_identifier_layout(self):
        def changed(path, text):
            return text.replace("len_and_hash: LenAndHash,", "len_and_hash: usize,") if path.name == "ident.rs" else text

        with self.assertRaisesRegex(ValueError, "Ident layout"):
            self.generate(changed)

    def test_option_layout_guards(self):
        _, java, rust = self.generate()
        self.assertIn("class JSStr", java)
        for name in ("LabelIdentifier", "BindingIdentifier", "oxc_allocator::Vec<ImportDeclarationSpecifier>", "oxc_str::JSStr"):
            self.assertIn(f"let absent: Option<{name}> = None;", rust)

    def test_inherited_tag_collision(self):
        with self.assertRaisesRegex(ValueError, "Invalid Oxc enum"):
            LAYOUT["expand"]("Derived", {"Derived": ({"Item": 1}, ["Base"]), "Base": ({"Other": 1}, [])})


if __name__ == "__main__":
    unittest.main()
