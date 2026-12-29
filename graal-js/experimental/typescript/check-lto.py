"""Check the actual release artifacts from the Elide linker path."""

import json
import os
from pathlib import Path
import re
import subprocess
import sys


def verify_leaves(seam, tools, library):
    # A native leaf may delay a safepoint. Check both Myna's contract and
    # the optimized machine code for this pinned Linux x86-64 build.
    schema = json.loads(seam.read_text())
    leaves = {"compatible", "park"}
    policies = {fn["logicalName"]: fn["nativeCallPolicy"] for fn in schema["functions"]}
    if (schema["bindingAbiVersion"] != 2 or
            {name for name, policy in policies.items() if policy == "INLINE_LEAF"} != leaves or
            any(policy != "TRANSITION" for name, policy in policies.items() if name not in leaves)):
        sys.exit(f"Unexpected Myna native call policies {policies}")
    for name in sorted(leaves):
        symbol = "graaljs_ts_" + name
        asm = subprocess.check_output([tools / "llvm-objdump", "--no-show-raw-insn",
                                       "--disassemble-symbols=" + symbol, library], text=True)
        instructions = re.findall(r"^\s*([0-9a-f]+):\s+(\w+)(.*)$", asm, re.M)
        addresses = {int(pc, 16) for pc, _, _ in instructions}
        if len(instructions) > 64 or not any(op.startswith("ret") for _, op, _ in instructions):
            sys.exit(f"Review the size and return of {symbol}\n{asm}")
        for pc, op, args in instructions:
            if op == "int" or op.startswith(("call", "loop", "rep", "sys")):
                sys.exit(f"Unexpected work in {symbol}\n{asm}")
            if op.startswith("j"):
                target = re.match(r"\s*0x([0-9a-f]+)", args)
                if not target or int(target[1], 16) not in addresses or int(target[1], 16) <= int(pc, 16):
                    sys.exit(f"Unexpected control flow in {symbol}\n{asm}")
    print("PASS Myna inline leaves and Haswell code for compatible and park")


def verify(build, tools):
    required = {"oxc_parser", "graaljs_typescript", "std"}
    artifacts = {}
    seam = None
    with build.open() as messages:
        for line in messages:
            msg = json.loads(line)
            if msg["reason"] == "build-script-executed" and "graaljs-typescript" in msg["package_id"]:
                seam = Path(msg["out_dir"]) / "myna" / "seam.json"
            if msg["reason"] == "compiler-artifact" and msg["target"]["name"] in required:
                artifacts[msg["target"]["name"]] = msg

    for name in sorted(required):
        if name not in artifacts:
            sys.exit(f"Missing release artifact for {name}")
        artifact = artifacts[name]
        if name == "oxc_parser" and artifact["features"]:
            sys.exit(f"Unexpected Oxc parser features in standalone build {artifact['features']}")
        if name == "std" and "panic-unwind" not in artifact["features"]:
            sys.exit("The FFM error boundary needs std with panic-unwind")
        archive = next(Path(p) for p in artifact["filenames"] if p.endswith(".rlib"))
        members = subprocess.check_output([tools / "llvm-ar", "t", archive], text=True).splitlines()
        obj = next(member for member in members if member.endswith(".rcgu.o"))
        data = subprocess.check_output([tools / "llvm-ar", "p", archive, obj])
        analysis = subprocess.check_output([tools / "llvm-bcanalyzer", "-"], input=data)
        if b"(GLOBALVAL_SUMMARY_BLOCK)" not in analysis:
            sys.exit(f"Missing ThinLTO module summary in {archive.name}")

    library = next(p for p in artifacts["graaljs_typescript"]["filenames"] if p.endswith(".so"))
    if seam is None:
        sys.exit("Missing Myna code generation output")
    verify_leaves(seam, tools, library)
    comments = subprocess.check_output([tools / "llvm-readelf", "-p", ".comment", library], text=True)
    linker = subprocess.check_output([tools / "ld.lld", "--version"], text=True).split()[:2]
    if "Linker: " + " ".join(linker) not in comments:
        sys.exit(f"Unexpected linker for {library}")
    print(f"PASS ThinLTO summaries for Oxc, TypeScript and Rust std, {' '.join(linker)}")


if __name__ == "__main__":
    verify(Path(os.environ["MX_ALT_OUTPUT_ROOT"]) / "ts/build.json",
           Path(os.environ["ELIDE_TOOLCHAIN_HOME"]) / "bin")
