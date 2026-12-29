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
        _, java, rust = self.generate()
        self.assertEqual(self.fields(java, "Ident"), {"ptr": 0, "len": 8, "hash": 12})
        self.assertIn("assert!(std::mem::size_of::<oxc_str::Ident>() == 16);", rust)
        self.assertIn("assert!(word as u32 == 3 && word >> 32 != 0);", rust)
        for field in ("ptr: NonNull<u8>,", "len_and_hash: LenAndHash,"):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "Ident layout"):
                self.generate(lambda path, text, old=field: text.replace(old, "field: usize,") if path.name == "ident.rs" else text)

    @staticmethod
    def fields(java, name):
        record = java.split(f"static final class {name} {{", 1)[1].split("}", 1)[0]
        return {key: int(value) for key, value in re.findall(r"static final int (\w+) = (\d+);", record)}

    def test_frontend_variant_classification(self):
        # Include inherited tags. Upgrading Oxc must force a decision for every
        # new case, even if the layout generator already understands its ABI.
        _, java, _ = self.generate()
        variants = {
            "Expression": {
                "runtime": {
                    "BooleanLiteral", "NullLiteral", "NumericLiteral", "BigIntLiteral", "RegExpLiteral",
                    "StringLiteral", "TemplateLiteral", "Identifier", "Super", "ArrayExpression",
                    "ArrowFunctionExpression", "AssignmentExpression", "AwaitExpression", "BinaryExpression",
                    "CallExpression", "ChainExpression", "ClassExpression", "ConditionalExpression",
                    "FunctionExpression", "ImportExpression", "LogicalExpression", "NewExpression",
                    "ObjectExpression", "ParenthesizedExpression", "SequenceExpression", "TaggedTemplateExpression",
                    "ThisExpression", "UnaryExpression", "UpdateExpression", "YieldExpression", "PrivateInExpression",
                    "ImportMeta", "NewTarget", "ComputedMemberExpression", "StaticMemberExpression",
                    "PrivateFieldExpression",
                },
                "tsx": {"JSXElement", "JSXFragment"},
                "type wrappers": {
                    "TSAsExpression", "TSSatisfiesExpression", "TSTypeAssertion", "TSNonNullExpression",
                    "TSInstantiationExpression",
                },
                "unsupported": {"V8IntrinsicExpression"},
            },
            "Statement": {
                "runtime": {
                    "BlockStatement", "BreakStatement", "ContinueStatement", "DebuggerStatement", "DoWhileStatement",
                    "EmptyStatement", "ExpressionStatement", "ForInStatement", "ForOfStatement", "ForStatement",
                    "IfStatement", "LabeledStatement", "ReturnStatement", "SwitchStatement", "ThrowStatement",
                    "TryStatement", "WhileStatement", "VariableDeclaration", "FunctionDeclaration",
                    "ClassDeclaration", "TSEnumDeclaration", "TSNamespaceDeclaration",
                },
                "rejected by Oxc TypeScript grammar": {"WithStatement"},
                "module": {
                    "ImportDeclaration", "ExportAllDeclaration", "ExportDefaultDeclaration", "ExportDeclaration",
                    "ExportNamedDeclaration", "ExportFromDeclaration", "TSImportEqualsDeclaration", "TSExportAssignment",
                },
                "erased": {
                    "TSTypeAliasDeclaration", "TSInterfaceDeclaration", "TSExternalModuleDeclaration",
                    "TSGlobalDeclaration", "TSNamespaceExportDeclaration",
                },
            },
        }
        for name, categories in variants.items():
            with self.subTest(name=name):
                expected = set()
                for category, tags in categories.items():
                    self.assertFalse(expected & tags, f"Duplicate {name} classification in {category}: {expected & tags}")
                    expected.update(tags)
                actual = self.fields(java, name).keys() - {"SIZE", "ALIGN", "PAYLOAD", "NONE"}
                self.assertSetEqual(expected, actual)

    def generate_with_shifted_field(self, name, field):
        def shifted(path, text):
            if path.name == "assert_layouts.rs":
                return re.sub(rf"offset_of!\({name}, {field}\) == \d+", f"offset_of!({name}, {field}) == 1", text)
            return text

        self.generate(shifted)

    def test_identifier_name_offsets_must_agree(self):
        with self.assertRaisesRegex(ValueError, "Incompatible Oxc identifier fields in IdentifierReference"):
            self.generate_with_shifted_field("IdentifierReference", "name")

    def test_optional_struct_guards(self):
        _, java, rust = self.generate()
        for name, field in (("CatchParameter", "pattern"), ("ClassHeritage", "expression")):
            with self.subTest(name=name):
                fields = self.fields(java, name)
                guard = rust.split(f"let absent: Option<{name}> = None;", 1)[1].split("let absent:", 1)[0]
                self.assertIn(f"size_of_val(&absent) == {fields['SIZE']}", guard)
                self.assertIn(f"ptr.add({fields[field]}).read() }} == {fields['NONE']}", guard)
        self.assertEqual(self.fields(java, "ClassHeritage")["NONE"], self.fields(java, "Expression")["NONE"])

    def test_incompatible_optional_struct_layouts(self):
        with self.assertRaisesRegex(ValueError, "Unexpected optional catch binding layout"):
            self.generate_with_shifted_field("CatchParameter", "pattern")
        with self.assertRaisesRegex(ValueError, "Unexpected optional heritage layout"):
            self.generate_with_shifted_field("ClassHeritage", "expression")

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
