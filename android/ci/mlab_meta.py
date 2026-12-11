#!/usr/bin/env python3
"""Self-contained IL2CPP metadata parser (v29..v31).

Parses the header table, then decodes Il2CppMethodDefinition records and
the string heap, printing method name -> declaring type. Auto-detects the
record stride (32 or 36 bytes) by sanity-checking nameIndex values.
"""
import struct, sys

SECTIONS = [
    "stringLiteral", "stringLiteralData", "string", "events", "properties",
    "methods", "parameterDefaultValues", "fieldDefaultValues", "fieldAndParameterDefaultValueData",
    "fieldMarshaledSizes", "parameters", "fields", "genericParameters",
    "genericParameterConstraints", "genericContainers", "nestedTypes",
    "interfaces", "vtableMethods", "interfaceOffsets", "typeDefinitions",
    "images", "assemblies", "fieldRefs", "referencedAssemblies",
    "attributeData", "attributeDataRange", "unresolvedVirtualCallParameterTypes",
    "unresolvedVirtualCallParameterRanges", "windowsRuntimeTypeNames",
    "windowsRuntimeStrings", "exportedTypeDefinitions",
]

MAGIC = 0xFAB11BAF


def parse_header(d):
    magic, version = struct.unpack_from("<II", d, 0)
    if magic != MAGIC:
        raise SystemExit(f"bad magic {magic:#x}")
    t = {}
    off = 8
    for name in SECTIONS:
        o, s = struct.unpack_from("<ii", d, off)
        t[name] = (o, s)
        off += 8
    return version, t


def cstr(d, base, off, limit):
    if off < 0 or off >= limit:
        return None
    p = base + off
    try:
        e = d.index(b"\0", p)
    except ValueError:
        return None
    if e - p > 512:
        return None
    return d[p:e].decode("utf-8", "replace")


def probe_stride(d, t):
    """Try 32 and 36-byte strides; pick the one whose nameIndex values are sane."""
    m_off, m_size = t["methods"]
    s_off, s_size = t["string"]
    for stride in (32, 36):
        n = m_size // stride
        hits = 0
        checked = 0
        for i in range(0, min(n, 400)):
            base = m_off + i * stride
            name_i = struct.unpack_from("<i", d, base)[0]
            checked += 1
            if cstr(d, s_off, name_i, s_size) is not None:
                hits += 1
        ratio = hits / max(1, checked)
        print(f"  stride={stride}: sane nameIndex {hits}/{checked} ({ratio*100:.1f}%)")
        if ratio > 0.95:
            return stride
    return None


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "global-metadata.dat"
    d = open(path, "rb").read()
    version, t = parse_header(d)
    print(f"metadata version={version} size={len(d)}")
    for k in ("string", "methods", "typeDefinitions", "images", "fields", "parameters"):
        o, s = t[k]
        print(f"  {k:18s} off={o:>10} size={s:>10}")

    s_off, s_size = t["string"]
    print("\n[string heap sample]")
    for i in range(6):
        v = cstr(d, s_off, i * 16, s_size)
        print(f"  +{i*16}: {v!r}")

    print("\n[probe stride]")
    stride = probe_stride(d, t)
    if stride is None:
        raise SystemExit("could not determine method record stride")
    print(f"  chosen stride={stride}")

    m_off, m_size = t["methods"]
    n_methods = m_size // stride
    print(f"\n[methods] total={n_methods}")

    rows = []
    for i in range(n_methods):
        base = m_off + i * stride
        name_i, decl, ret = struct.unpack_from("<iii", d, base)
        nm = cstr(d, s_off, name_i, s_size)
        if nm and nm not in ("", "<Module>"):
            rows.append((i, nm, decl, ret))

    print(f"  readable names: {len(rows)}")
    print("\n[first 20]")
    for i, nm, decl, ret in rows[:20]:
        print(f"  [{i:>6}] {nm:<46} decl={decl:>6} ret={ret:>6}")

    # story 相关
    print("\n[story / scenario related]")
    hits = [r for r in rows if any(k in r[1].lower() for k in ("story", "scenario"))]
    print(f"  hits={len(hits)}")
    for i, nm, decl, ret in hits[:40]:
        print(f"  [{i:>6}] {nm}")

    # types
    t_off, t_size = t["typeDefinitions"]
    for stride_t in (88, 100, 112):
        if t_size % stride_t == 0:
            print(f"\n[typeDefinitions] size={t_size} divisible by {stride_t} -> {t_size//stride_t} types")
            break

    # 导出方法名清单
    with open("methods.txt", "w", encoding="utf-8") as f:
        for i, nm, decl, ret in rows:
            f.write(f"{i}\t{nm}\t{decl}\t{ret}\n")
    print(f"\nwrote methods.txt ({len(rows)} lines)")


if __name__ == "__main__":
    main()
