#!/usr/bin/env python3
"""Export RVA<->name tables from an Il2CppDumper dump."""
import re, sys

RE_RVA = re.compile(r"//\s*RVA:\s*(0x[0-9A-Fa-f]+)\s+VA:\s*(0x[0-9A-Fa-f]+)")
RE_TYPE = re.compile(r"^\s*(?:public|private|internal|protected|static|sealed|abstract|partial|\s)*\b(class|struct|interface|enum)\s+([A-Za-z_][\w`<>,\.]*)")
RE_NAME = re.compile(r"\b([A-Za-z_][\w]*)\s*\(")


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "all_dump.cs"
    txt = open(path, "rb").read().decode("utf-8", "replace")
    cur = "?"
    pending = None
    rows = []
    for line in txt.split("\n"):
        mt = RE_TYPE.match(line)
        if mt:
            cur = mt.group(2)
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
            nm = m.group(1) if m else "<unknown>"
            rows.append((pending, cur, nm, s[:140]))
            pending = None
    with open("rva_table.txt", "w", encoding="utf-8") as f:
        f.write("# rva\ttype\tmethod\tsig\n")
        for rva, t, n, sig in rows:
            f.write(f"{rva:#012x}\t{t}\t{n}\t{sig}\n")
    print(f"rva_table.txt: {len(rows)} entries")


if __name__ == "__main__":
    main()
