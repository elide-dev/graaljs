"""Generate JVM and Native Image layout constants from the pinned Oxc checkout.

Consume ast_tools size/offset assertions, explicit Rust enum tags and Oxc's
raw-transfer niche values. Recompile layout assertions in release builds too.
"""

import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys


TARGET = "x86_64-unknown-linux-gnu"
KEYWORDS = set("""
    abstract assert boolean break byte case catch char class const continue default do double
    else enum extends false final finally float for goto if implements import instanceof int
    interface long native new null package private protected public return short static strictfp
    super switch synchronized this throw throws transient true try void volatile while _
""".split())


def checkout():
    if os.environ["TARGET"] != TARGET:
        raise ValueError(f"Oxc layout generation currently requires {TARGET}")
    data = subprocess.check_output([os.environ.get("CARGO", "cargo"), "metadata", "--format-version", "1",
                                    "--locked", "--offline", "--filter-platform", TARGET],
                                   env={k: v for k, v in os.environ.items() if k != "CARGO_MAKEFLAGS"})
    ast, = [pkg for pkg in json.loads(data)["packages"] if pkg["name"] == "oxc_ast"]
    return Path(ast["manifest_path"]).parents[2]


def read(path):
    print(f"cargo:rerun-if-changed={path}")
    return path.read_text(encoding="utf-8")


def layouts(source, rust, requested=None):
    # Oxc itself only checks these in debug mode. Keep the checks for release.
    block = source.split('#[cfg(target_pointer_width = "64")]\nconst _: () = {', 1)[1].split("\n};", 1)[0]
    records = {}
    for line in block.splitlines():
        line = line.strip()
        if not line or line.startswith("//"):
            continue
        if match := re.fullmatch(r"assert!\((size|align)_of::<(\w+)>\(\) == (\d+)\);", line):
            field, name, value = match.groups()
            field = field.upper()
        elif match := re.fullmatch(r"assert!\(offset_of!\((\w+), ((?:r#)?\w+)\) == (\d+)\);", line):
            name, field, value = match.groups()
        else:
            raise ValueError(f"Unknown Oxc layout assertion: {line}")
        if requested is None or name in requested:
            rust.append("    " + line)
            record = records.setdefault(name, {})
            if field in record:
                raise ValueError(f"Duplicate Oxc field {name}.{field}")
            record[field] = int(value)
    if not records or (requested is not None and records.keys() != requested):
        raise ValueError("Missing Oxc layouts")
    return records


def enums(source):
    # #[ast] emits repr(u8) for fieldless enums and repr(C, u8) otherwise.
    # INHERIT copies the base variants with their original discriminants.
    for name, body in re.findall(r"^pub enum (\w+)(?:<'a>)? \{\n(.*?)^\}", source, re.M | re.S):
        variants, parents = {}, []
        for line in body.splitlines():
            line = line.strip()
            if not line or line.startswith(("//", "#[")):
                continue
            if match := re.fullmatch(r"INHERIT\((\w+)<'a>\),", line):
                parents.append(match[1])
            elif match := re.fullmatch(r"(\w+)(?:\([^()]+\))? = (\d+),", line):
                variants[match[1]] = int(match[2])
            else:
                raise ValueError(f"Unknown Oxc variant in {name}: {line}")
        yield name, (variants, parents)


def expand(name, definitions):
    variants, parents = definitions[name]
    tags = variants.copy()
    for base in parents:
        tags.update(expand(base, definitions))
    if not tags or len(set(tags.values())) != len(tags) or max(tags.values()) > 255:
        raise ValueError(f"Invalid Oxc enum {name}")
    return tags


def generate(root, output):
    ast = root / "crates/oxc_ast/src"
    syntax = root / "crates/oxc_syntax/src"
    kinds = read(ast / "generated/ast_kind.rs")
    ids = dict(enums(kinds.split("pub enum AstKind", 1)[0]))["AstType"][0]
    maximum = int(re.search(r"pub const AST_TYPE_MAX: u8 = (\d+);", kinds)[1])
    if list(ids.values()) != list(range(maximum + 1)):
        raise ValueError("Expected dense Oxc AstType IDs")

    rust = ["const _: () = {", "    use oxc_ast::ast::*;", "    use std::mem::{size_of, align_of, offset_of};"]
    operators = read(syntax / "operator.rs")
    definitions = dict(enums(operators))
    records = layouts(read(syntax / "generated/assert_layouts.rs"), rust, definitions.keys())
    records.update(layouts(read(root / "crates/oxc_span/src/generated/assert_layouts.rs"), rust, {"Span"}))
    records.update(layouts(read(ast / "generated/assert_layouts.rs"), rust))
    # The native reader reads an AST span with one aligned little-endian load.
    if records["Span"] != {"SIZE": 8, "ALIGN": 8, "start": 0, "end": 4}:
        raise ValueError("Unexpected Oxc Span layout")
    for name, fields in records.items():
        if "span" in fields and (fields["span"] != 0 or fields["ALIGN"] < 8):
            raise ValueError(f"Expected an aligned leading span on {name}")
    # Include definitions as well as numeric offsets. For example, changing
    # a Box's pointee does not change the pointer's size or alignment.
    digest = hashlib.sha256(TARGET.encode())
    digest.update(operators.encode())
    for path in sorted((ast / "ast").glob("*.rs")):
        source = read(path)
        digest.update(source.encode())
        definitions.update(enums(source))

    for name, value in ids.items():
        rust.append(f"    assert!(oxc_ast::AstType::{name} as u8 == {value});")
    for name in definitions:
        fields = records[name]
        tags = expand(name, definitions)
        if fields["SIZE"] == 1:
            for variant, value in tags.items():
                rust.append(f"    assert!({name}::{variant} as u8 == {value});")
        else:
            fields["PAYLOAD"] = fields["ALIGN"]
        fields.update(tags)
    rust.append("};")

    # The Oxc arena Vec has a pointer followed by a u32 length.
    vec = read(root / "crates/oxc_allocator/src/vec2/raw_vec.rs")
    if not re.search(r"#\[repr\(C\)\]\s*pub struct RawVec<[^>]+> \{\s*ptr: NonNull<T>,\s*len: u32,", vec):
        raise ValueError("Oxc arena Vec no longer has the expected pointer and u32 length")
    digest.update(vec.encode())
    raw = read(root / "tasks/ast_tools/src/generators/raw_transfer.rs")
    records["Vec"] = {
        field.lower(): int(re.search(rf"const VEC_{field}_FIELD_OFFSET: u32 = (\d+);", raw)[1])
        for field in ("PTR", "LEN")
    }

    # A Rust compiler change can affect Option<T> even if T's layout is unchanged.
    # Use the exact tags expected by Oxc and verify them against our own rustc.
    js = read(root / "napi/parser/src-js/generated/deserialize/ts.js")
    rust.append("const _: () = {\n    use oxc_ast::ast::*;")
    condition = r"deserializeOption(\w+) = \(pos\) =>\s*\(?uint8\[pos\] === (\d+) \? null : deserialize\1\(pos\)"
    for name, value in re.findall(condition, js):
        if name in definitions:
            records[name]["NONE"] = int(value)
            rust.extend([
                f"    let absent: Option<{name}> = None;",
                f"    assert!(std::mem::size_of_val(&absent) == {records[name]['SIZE']});",
                "    // SAFETY: Oxc's optional repr(u8) discriminant occupies byte zero.",
                f"    assert!(unsafe {{ std::ptr::from_ref(&absent).cast::<u8>().read() }} == {value});",
            ])
    # Optional structs use a niche inside their leading inline enum.
    for ty, field in (("CatchParameter", "pattern"), ("ClassHeritage", "expression")):
        offset = records[ty][field]
        if ty == "CatchParameter":
            tag = re.search(r"deserializeOptionCatchParameter = \(pos\) =>\s*uint8\[pos \+ (\d+)\] === (\d+) \? null", js)
            if not tag or int(tag[1]) != offset:
                raise ValueError("Unexpected optional catch binding layout")
            none = int(tag[2])
        else:
            if offset != 0 or f"superClass = deserializeOptionExpression(pos + {records['Class']['heritage']})" not in js:
                raise ValueError("Unexpected optional heritage layout")
            none = records["Expression"]["NONE"]
        records[ty]["NONE"] = none
        rust.extend([
            f"    let absent: Option<{ty}> = None;",
            f"    assert!(std::mem::size_of_val(&absent) == {records[ty]['SIZE']});",
            "    let ptr = std::ptr::from_ref(&absent).cast::<u8>();",
            "    // SAFETY: Oxc checks the inline enum discriminant to detect None.",
            f"    assert!(unsafe {{ ptr.add({offset}).read() }} == {none});",
        ])
    # All identifier nodes have a Span and an Ident in the same positions.
    # Check the packed hash before using it as a lookup hint in the JVM reader.
    ident = read(root / "crates/oxc_str/src/ident.rs")
    if not re.search(r"#\[repr\(C\)\]\s*pub struct Ident<'a> \{\s*ptr: NonNull<u8>,\s*len_and_hash: LenAndHash,", ident):
        raise ValueError("Unexpected Oxc Ident layout")
    for node in ("IdentifierName", "IdentifierReference", "BindingIdentifier"):
        if records[node]["span"] != 0 or records[node]["name"] != records["IdentifierName"]["name"]:
            raise ValueError(f"Incompatible Oxc identifier fields in {node}")
    digest.update(ident.encode())
    records["Ident"] = {"ptr": 0, "len": 8, "hash": 12}
    rust.extend([
        "    assert!(std::mem::size_of::<oxc_str::Ident>() == 16);",
        '    let name = oxc_str::static_ident!("Oxc");',
        "    let ptr = std::ptr::from_ref(&name).cast::<u8>();",
        "    // SAFETY: repr(C) Ident contains a pointer and packed length/hash word.",
        "    let word = unsafe { ptr.add(8).cast::<u64>().read() };",
        "    assert!(word as u32 == 3 && word >> 32 != 0);",
    ])
    # Option<identifier>, Option<Vec> and Option<JSStr> use the null pointer niche.
    # Ask rustc to evaluate each assumption at compile time, including in release.
    js_str = read(root / "crates/oxc_str/src/js_str.rs")
    if not re.search(r"#\[repr\(C\)\]\s*pub struct JSStr<'a> \{\s*ptr: NonNull<u8>,\s*len_and_flags: LenAndFlags,", js_str):
        raise ValueError("Unexpected Oxc JSStr layout")
    if "len = int32[pos32 + 2]" not in js or "uint8[pos + 12] === 0" not in js:
        raise ValueError("Unexpected Oxc JSStr length or flag offset")
    digest.update(js_str.encode())
    records["JSStr"] = {"ptr": 0, "len": 8, "flags": 12}
    for ty, offset in [
        ("BindingIdentifier", "std::mem::offset_of!(BindingIdentifier, name)"),
        ("LabelIdentifier", "std::mem::offset_of!(LabelIdentifier, name)"),
        ("oxc_allocator::Vec<ImportDeclarationSpecifier>", "0"),
        ("oxc_str::JSStr", "0"),
    ]:
        rust.extend([
            f"    let absent: Option<{ty}> = None;",
            f"    assert!(std::mem::size_of_val(&absent) == std::mem::size_of::<{ty}>());",
            "    let ptr = std::ptr::from_ref(&absent).cast::<u8>();",
            f"    let offset = {offset};",
            "    // SAFETY: read only the initialized null pointer niche of None.",
            "    assert!(unsafe { ptr.add(offset).cast::<*const u8>().read() }.is_null());",
        ])
    rust.extend([
        "    assert!(std::mem::size_of::<oxc_str::JSStr>() == 16);",
        "    let value = oxc_str::JSStr::empty();",
        "    let ptr = std::ptr::from_ref(&value).cast::<u8>();",
        "    // SAFETY: repr(C) JSStr has a pointer followed by a packed u64 on this target.",
        "    assert!(unsafe { ptr.add(8).cast::<u64>().read() } == 0);",
        "};",
    ])
    for name in ("Expression", "Statement", "TSAccessibility"):
        if "NONE" not in records[name]:
            raise ValueError(f"Missing Oxc Option<{name}> discriminant")

    java = ["    private static final String[] KINDS = {"]
    java.extend(f'        "{name}",' for name in ids)
    java.extend([
        "    };",
        "",
        "    static String kind(int id) {",
        "        if (id < 0 || id >= KINDS.length) {",
        '            throw new IllegalStateException("Unknown Oxc type " + id);',
        "        }",
        "        return KINDS[id];",
        "    }",
    ])
    for name, fields in records.items():
        java.append(f"    static final class {name} {{")
        for field, value in fields.items():
            field = field.removeprefix("r#")
            if field in KEYWORDS:
                field += "_"
            java.append(f"        static final int {field} = {value};")
        java.append("    }")
    # JSX text and attribute literals carry raw entities. Share Oxc's canonical
    # table without a native transition per escape or an AST transform pass.
    entities = read(syntax / "xml_entities.rs").split("phf_map! {", 1)[1].split("};", 1)[0]
    java.extend(["    static int jsxEntity(String name) {", "        return switch (name) {"])
    for line in entities.strip().splitlines():
        match = re.fullmatch(r'"([a-zA-Z0-9]+)" => \'(?:\\u\{([0-9a-fA-F]+)\}|(.))\',', line.strip())
        if not match:
            raise ValueError(f"Unknown Oxc entity {line}")
        value = int(match[2], 16) if match[2] else ord(match[3])
        java.append(f'            case "{match[1]}" -> {value};')
    java.extend(["            default -> -1;", "        };", "    }"])
    body = "\n".join(java)
    digest.update(body.encode())
    fingerprint = digest.hexdigest()[:16]
    java = f"""// Generated by generate-layout.py from Oxc. Do not edit.
package com.oracle.truffle.js.typescript;

final class OxcLayout {{
    static final long LAYOUT_ID = 0x{fingerprint}L;
{body}
}}
"""
    rust.insert(0, f"pub const LAYOUT_ID: u64 = 0x{fingerprint};")
    (output / "OxcLayout.java").write_text(java, encoding="utf-8")
    (output / "layout.rs").write_text("\n".join(rust) + "\n", encoding="utf-8")


if __name__ == "__main__":
    generate(checkout() if sys.argv[1] == "--from-cargo" else Path(sys.argv[1]).resolve(), Path(sys.argv[2]))
