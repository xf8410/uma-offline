#!/usr/bin/env python3
"""Self-made IL2CPP method disassembler (works with Il2CppDumper "RVA:/VA:" dumps)."""
import struct, sys, re

try:
    import capstone
except ImportError:
    capstone = None

RE_RVA = re.compile(r"//\s*RVA:\s*(0x[0-9A-Fa-f]+)\s+VA:\s*(0x[0-9A-Fa-f]+)")
RE_TYPE = re.compile(r"^\s*(?:public|private|internal|protected|static|sealed|abstract|partial|\s)*\b(class|struct|interface|enum)\s+([A-Za-z_][\w`<>,\.]*)")
RE_SIG = re.compile(r"^\s*(?:public|private|internal|protected|static|virtual|override|abstract|sealed|extern|unsafe|new|readonly|\s)+[\w<>\[\],\.\?]+\s+([A-Za-z_][\w]*)\s*\(")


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
            flags = struct.unpack_from("<I", self.d, o + 4)[0]
            p_off = struct.unpack_from("<Q", self.d, o + 8)[0]
            p_va = struct.unpack_from("<Q", self.d, o + 16)[0]
            p_fsz = struct.unpack_from("<Q", self.d, o + 32)[0]
            self.segs.append((p_va, p_off, p_fsz, flags))
        print(f"ELF: {len(self.segs)} PT_LOAD")
        for va, off, fsz, fl in self.segs:
            print(f"  va={va:#012x} off={off:#010x} {fsz/1048576:7.1f}MB flags={fl}")

    def read(self, rva, n):
        for va, off, fsz, fl in self.segs:
            if va <= rva < va + fsz:
                o = off + (rva - va)
                return self.d[o:o + n]
        return None


def parse_dump(path):
    """Yield dicts: type, name, rva. Signatures follow the RVA comment."""
    txt = open(path, "rb").read().decode("utf-8", "replace")
    lines = txt.split("\n")
    cur_type = "?"
    out = []
    pending_rva = None
    for i, line in enumerate(lines):
        mt = RE_TYPE.match(line)
        if mt:
            cur_type = mt.group(2)
            pending_rva = None
            continue
        mr = RE_RVA.search(line)
        if mr:
            pending_rva = int(mr.group(1), 16)
            continue
        if pending_rva is not None:
            s = line.strip()
            if not s or s.startswith("//") or s in ("{", "}"):
                continue
            ms = RE_SIG.match(line)
            name = ms.group(1) if ms else None
            if name is None:
                m2 = re.search(r"\b([A-Za-z_][\w]*)\s*\(", line)
                name = m2.group(1) if m2 else "<unknown>"
            out.append(dict(type=cur_type, name=name, rva=pending_rva, sig=s[:120]))
            pending_rva = None
    return out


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
        methods = [m for m in methods
                   if keyword.lower() in m["type"].lower() or keyword.lower() in m["name"].lower()]
        print(f"matching '{keyword}': {len(methods)}")

    if not methods:
        return

    if capstone is None:
        for m in methods[:limit]:
            print(f"  {m['type']}.{m['name']}  RVA={m['rva']:#x}")
        return

    md = capstone.Cs(capstone.CS_ARCH_ARM64, capstone.CS_MODE_ARM)
    for m in methods[:limit]:
        rva = m["rva"]
        print(f"\n=== {m['type']}.{m['name']}  RVA={rva:#x} ===")
        print(f"    {m['sig']}")
        code = elf.read(rva, 192)
        if code is None:
            print("  (RVA not in any PT_LOAD)")
            continue
        n = 0
        for ins in md.disasm(code, rva):
            print(f"  {ins.address:#010x}:  {ins.mnemonic:<8} {ins.op_str}")
            n += 1
            if n >= 20:
                print("  ...")
                break


if __name__ == "__main__":
    main()
