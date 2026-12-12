#!/usr/bin/env python3
"""Self-made IL2CPP decompiler-ish tool.

Everything from scratch (no Cpp2IL / Il2CppDumper / IDA):
  * ELF64 ARM64 parser  -> RVA / file offset mapping
  * dump parser         -> RVA <-> method name tables (both directions)
  * capstone driver     -> annotated disassembly
  * annotation pass     -> resolves bl targets to method names, marks field offsets

Usage:
  mlab_decomp.py libil2cpp.so all_dump.cs [keyword] [limit] [max_insns]
"""
import struct, sys, re

import capstone

RE_RVA = re.compile(r"//\s*RVA:\s*(0x[0-9A-Fa-f]+)\s+VA:\s*(0x[0-9A-Fa-f]+)")
RE_TYPE = re.compile(r"^\s*(?:public|private|internal|protected|static|sealed|abstract|partial|\s)*\b(class|struct|interface|enum)\s+([A-Za-z_][\w`<>,\.]*)")
RE_NAME = re.compile(r"\b([A-Za-z_][\w]*)\s*\(")


class Elf:
    def __init__(self, path):
        self.d = open(path, "rb").read()
        assert self.d[:4] == b"\x7fELF"
        e_phoff = struct.unpack_from("<Q", self.d, 0x20)[0]
        e_phentsize = struct.unpack_from("<H", self.d, 0x36)[0]
        e_phnum = struct.unpack_from("<H", self.d, 0x38)[0]
        self.segs = []
        for i in range(e_phnum):
            o = e_phoff + i * e_phentsize
            if struct.unpack_from("<I", self.d, o)[0] != 1:
                continue
            fl = struct.unpack_from("<I", self.d, o + 4)[0]
            p_off = struct.unpack_from("<Q", self.d, o + 8)[0]
            p_va = struct.unpack_from("<Q", self.d, o + 16)[0]
            p_fsz = struct.unpack_from("<Q", self.d, o + 32)[0]
            self.segs.append((p_va, p_off, p_fsz, fl))

    def read(self, rva, n):
        for va, off, fsz, fl in self.segs:
            if va <= rva < va + fsz:
                o = off + (rva - va)
                return self.d[o:o + n]
        return None

    def is_exec(self, rva):
        for va, off, fsz, fl in self.segs:
            if va <= rva < va + fsz:
                return bool(fl & 1)
        return False


def parse_dump(path):
    """Build both rva->(type,name) and (type,name)->rva."""
    txt = open(path, "rb").read().decode("utf-8", "replace")
    cur_type = "?"
    by_rva = {}
    out = []
    pending = None
    for line in txt.split("\n"):
        mt = RE_TYPE.match(line)
        if mt:
            cur_type = mt.group(2)
            pending = None
            continue
        mr = RE_RVA.search(line)
        if mr:
            pending = int(mr.group(1), 16)
            continue
        if pending is not None:
            s = line.strip()
            if not s or s.startswith("//") or s in ("{", "}"):
                continue
            m = RE_NAME.search(line)
            name = m.group(1) if m else "<unknown>"
            rec = dict(type=cur_type, name=name, rva=pending, sig=s[:160])
            out.append(rec)
            by_rva.setdefault(pending, rec)
            pending = None
    return out, by_rva


def annotate(ins, by_rva, elf):
    """Return an extra comment for the instruction."""
    notes = []
    mn = ins.mnemonic
    op = ins.op_str

    if mn in ("bl", "b") and op.startswith("#0x"):
        try:
            tgt = int(op[1:], 16)
        except ValueError:
            tgt = None
        if tgt is not None:
            r = by_rva.get(tgt)
            if r:
                notes.append(f"-> {r['type']}.{r['name']}")
            elif elf.is_exec(tgt):
                notes.append("-> sub_%x" % tgt)
            elif mn == "b" and tgt in by_rva:
                notes.append(f"-> {by_rva[tgt]['type']}.{by_rva[tgt]['name']}")

    # 字段/结构偏移： [reg, #0xNN]
    m = re.search(r"\[(\w+),\s*#(0x[0-9a-f]+)\]", op)
    if m and mn.startswith("ldr") or (m and mn.startswith("str")):
        try:
            off = int(m.group(2), 16)
        except ValueError:
            off = None
        if off is not None and off >= 0x8:
            notes.append(f"field+{off:#x}")

    # adrp 高位地址（可能是静态字段或字符串）
    if mn == "adrp" and op.startswith("x") is False:
        pass

    return "  ; " + " | ".join(notes) if notes else ""


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return
    so, dump = sys.argv[1], sys.argv[2]
    kw = sys.argv[3] if len(sys.argv) > 3 else ""
    limit = int(sys.argv[4]) if len(sys.argv) > 4 else 6
    max_ins = int(sys.argv[5]) if len(sys.argv) > 5 else int(__import__("os").environ.get("MAX_INS", "30"))

    elf = Elf(so)
    methods, by_rva = parse_dump(dump)
    print(f"ELF segments={len(elf.segs)}  methods={len(methods)}  unique_rva={len(by_rva)}")

    if kw:
        methods = [m for m in methods if kw.lower() in m["type"].lower() or kw.lower() in m["name"].lower()]
        print(f"matching '{kw}': {len(methods)}")

    md = capstone.Cs(capstone.CS_ARCH_ARM64, capstone.CS_MODE_ARM)
    for m in methods[:limit]:
        print(f"\n{'='*72}")
        print(f"{m['type']}.{m['name']}   RVA={m['rva']:#x}")
        print(f"  sig: {m['sig']}")
        code = elf.read(m["rva"], max_ins * 4 + 64)
        if code is None:
            print("  (RVA outside PT_LOAD)")
            continue
        n = 0
        for ins in md.disasm(code, m["rva"]):
            note = annotate(ins, by_rva, elf)
            print(f"  {ins.address:#010x}  {ins.mnemonic:<8} {ins.op_str}{note}")
            n += 1
            if n >= max_ins:
                print("  ...")
                break


if __name__ == "__main__":
    main()
