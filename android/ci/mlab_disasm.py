#!/usr/bin/env python3
"""Self-made IL2CPP method disassembler.

Pipeline:
  1. parse ELF64 (ARM64) program headers -> RVA/file-offset mapping
  2. read method RVA list from a dump.cs style file (Il2CppDumper output)
  3. disassemble N instructions at each RVA with capstone
  4. print "Type.Method  RVA  <asm>" so the logic is readable

Usage:
  mlab_disasm.py libil2cpp.so dump_cs.bin [keyword] [max_methods]
"""
import struct, sys, re

try:
    import capstone
except ImportError:
    capstone = None


class Elf:
    def __init__(self, path):
        self.d = open(path, "rb").read()
        assert self.d[:4] == b"\x7fELF", "not ELF"
        assert self.d[4] == 2, "not ELF64"
        e_phoff = struct.unpack_from("<Q", self.d, 0x20)[0]
        e_phentsize = struct.unpack_from("<H", self.d, 0x36)[0]
        e_phnum = struct.unpack_from("<H", self.d, 0x38)[0]
        self.segs = []
        for i in range(e_phnum):
            off = e_phoff + i * e_phentsize
            p_type = struct.unpack_from("<I", self.d, off)[0]
            if p_type != 1:  # PT_LOAD
                continue
            p_flags = struct.unpack_from("<I", self.d, off + 4)[0]
            p_offset = struct.unpack_from("<Q", self.d, off + 8)[0]
            p_vaddr = struct.unpack_from("<Q", self.d, off + 16)[0]
            p_filesz = struct.unpack_from("<Q", self.d, off + 32)[0]
            p_memsz = struct.unpack_from("<Q", self.d, off + 40)[0]
            self.segs.append(dict(off=p_offset, va=p_vaddr, fsz=p_filesz, msz=p_memsz, flags=p_flags))
        print(f"ELF: {len(self.segs)} PT_LOAD segments")
        for s in self.segs:
            print(f"  va={s['va']:#012x} off={s['off']:#010x} fsz={s['fsz']//1024:>7}KB flags={s['flags']}")

    def rva_to_off(self, rva):
        for s in self.segs:
            if s["va"] <= rva < s["va"] + s["fsz"]:
                return s["off"] + (rva - s["va"])
        return None

    def read_at(self, rva, n):
        o = self.rva_to_off(rva)
        if o is None:
            return None
        return self.d[o:o + n]


def parse_dump(path):
    """Yield (type, method, rva) from Il2CppDumper dump.cs text."""
    txt = open(path, "rb").read().decode("utf-8", "replace")
    cur_type = None
    out = []
    for line in txt.split("\n"):
        m = re.match(r"\s*(?:public|private|internal|protected).*?\b(class|struct|interface|enum)\s+([A-Za-z_][\w`<>]*)", line)
        if m:
            cur_type = m.group(2)
            continue
        m = re.search(r"//\s*RVA:\s*(0x[0-9A-Fa-f]+)\s*Offset:\s*(0x[0-9A-Fa-f]+)\s*VA:\s*(0x[0-9A-Fa-f]+)", line)
        if m:
            rva = int(m.group(1), 16)
            # 上一行是签名，从中抽方法名
            prev = out[-1]["sig"] if out and out[-1].get("sig") else ""
            name = "?"
            mm = re.search(r"\b([A-Za-z_][\w]*)\s*\(", prev)
            if mm:
                name = mm.group(1)
            out.append(dict(type=cur_type, name=name, rva=rva, sig=prev))
            continue
        s = line.strip()
        if s and not s.startswith("//") and "{" not in s and "}" not in s:
            if out:
                out[-1]["sig"] = s
            else:
                out.append({"sig": s})
    return [r for r in out if "rva" in r]


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return
    so, dump = sys.argv[1], sys.argv[2]
    keyword = sys.argv[3] if len(sys.argv) > 3 else ""
    limit = int(sys.argv[4]) if len(sys.argv) > 4 else 8

    elf = Elf(so)
    methods = parse_dump(dump)
    print(f"\ndump: {len(methods)} methods with RVA")

    if keyword:
        methods = [m for m in methods if keyword.lower() in (m["name"] or "").lower()
                   or keyword.lower() in (m["type"] or "").lower()]
        print(f"matching '{keyword}': {len(methods)}")

    if capstone is None:
        print("capstone 未安装，只输出 RVA 清单")
        for m in methods[:limit]:
            print(f"  {m['type']}.{m['name']}  RVA={m['rva']:#x}")
        return

    md = capstone.Cs(capstone.CS_ARCH_ARM64, capstone.CS_MODE_ARM)
    md.detail = False

    for m in methods[:limit]:
        rva = m["rva"]
        code = elf.read_at(rva, 256)
        print(f"\n=== {m['type']}.{m['name']}  RVA={rva:#x} ===")
        if code is None:
            print("  (RVA 不在任何 PT_LOAD 段内)")
            continue
        n = 0
        for ins in md.disasm(code, rva):
            print(f"  {ins.address:#x}:  {ins.mnemonic:<8} {ins.op_str}")
            n += 1
            if n >= 24:
                break


if __name__ == "__main__":
    main()
