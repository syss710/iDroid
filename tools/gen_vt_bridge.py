#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Build only iDroid's freestanding screen adapter; no iOS SDK or firmware needed."""
import argparse
from pathlib import Path
import struct
import subprocess
import tempfile

root = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser()
parser.add_argument("--bin", type=Path, help="NDK 27 LLVM bin directory")
args = parser.parse_args()
clang = args.bin / "clang" if args.bin else "clang"
with tempfile.TemporaryDirectory() as tmp:
    obj = Path(tmp) / "screen.o"
    subprocess.run([str(clang), "--target=arm64-apple-ios15.0", "-Oz",
                    "-mllvm", "-enable-machine-outliner=never", "-ffreestanding",
                    "-fno-builtin", "-ffixed-x18", "-fno-stack-protector",
                    "-fno-unwind-tables", "-fno-asynchronous-unwind-tables",
                    "-c", str(root / "guest/screen/vt_bridge.c"), "-o", str(obj)], check=True)
    data = obj.read_bytes()

# Accept only a sole __text with no external relocations, loaded at offset zero.
def u32(i):
    return struct.unpack_from("<I", data, i)[0]


if u32(0) != 0xfeedfacf or u32(4) != 0x100000c or u32(12) != 1:
    raise ValueError("expected arm64 Mach-O object")
code = None
i = 32
for _ in range(u32(16)):
    if u32(i) == 0x19:
        s = i + 72
        if (code is not None or u32(i + 64) != 1 or data[s:s+7] != b"__text\0"
                or u32(s + 32) or u32(s + 36) or u32(s + 60)):
            raise ValueError("screen adapter must have one relocation-free text section")
        size, off = u32(s + 40), u32(s + 48)
        code = data[off:off+size]
    i += u32(i + 4)
if not code or len(code) > 4096 or len(code) % 4:
    raise ValueError("invalid adapter size")
words = struct.unpack(f"<{len(code)//4}I", code)
lines = ["// SPDX-License-Identifier: GPL-3.0-or-later",
         "// Code generated from guest/screen/vt_bridge.c by tools/gen_vt_bridge.py; DO NOT EDIT.",
         "package main", "", "var screenAdapter = []uint32{"]
for off in range(0, len(words), 6):
    lines.append("\t" + ", ".join(f"0x{v:08x}" for v in words[off:off+6]) + ",")
lines.append("}")
(root / "tools/fwprep/vt_bridge_generated.go").write_bytes(("\n".join(lines) + "\n").encode())
