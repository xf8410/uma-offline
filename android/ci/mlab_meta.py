#!/usr/bin/env python3
"""Minimal IL2CPP global-metadata parser (v29..v31).

Reads the header section table, then walks typeDefinitions/methods/images
to print method name -> RVA mapping.  No Il2CppDumper needed.
"""
import struct, sys, json

# v31 header: magic, version, then N (offset,size) pairs.
# Section order per libil2cpp Il2CppGlobalMetadataHeader (v29+):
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


def parse_header(d):
    magic, version = struct.unpack_from("<II", d, 0)
    if magic != 0xFAB11BAF:
        raise SystemExit(f"bad magic {magic:#x}")
    table = {}
    off = 8
    for name in SECTIONS:
        o, s = struct.unpack_from("<ii", d, off)
        table[name] = (o, s)
        off += 8
    return version, table


def read_str(d, base, off):
    p = base + off
    e = d.index(b"\0", p)
    return d[p:e].decode("utf-8", "replace")


def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "global-metadata.dat"
    d = open(path, "rb").read()
    version, t = parse_header(d)
    print(f"version={version}  size={len(d)}")
    for k in ("string", "methods", "typeDefinitions", "images", "assemblies", "fields", "parameters"):
        o, s = t[k]
        print(f"  {k:22s} off={o:>10} size={s:>10}  ({s and 'ok' or 'empty'})")

    # methods: Il2CppMethodDefinition { nameIndex(i32), declaringType(i32), returnType(i32),
    #            parameterStart(i32), genericContainerIndex(i32), token(u32),
    #            flags(u16), iflags(u16), slot(u16), parameterCount(u16) }  = 32 bytes
    m_off, m_size = t["methods"]
    s_off, _ = t["string"]
    n_methods = m_size // 32
    print(f"\nmethods: {n_methods}")
    rows = []
    for i in range(min(n_methods, 5)):
        base = m_off + i * 32
        name_i, decl, ret, pstart, gci, token, flags, iflags, slot, pcount = struct.unpack_from("<iiiiiIHHHH", d, base)
        rows.append((i, read_str(d, s_off, name_i), decl, token))
    for i, nm, decl, tok in rows:
        print(f"  [{i}] {nm}  decl={decl}  token={tok:#x}")

    # typeDefinitions: Il2CppTypeDefinition = 4+4*4+... ; we only need nameIndex + methodStart
    t_off, t_size = t["typeDefinitions"]
    n_types = t_size // 88  # v29+ TypeDefinition is 88 bytes
    print(f"\ntypeDefinitions: {n_types}")
    for i in range(min(n_types, 3)):
        base = t_off + i * 88
        name_i, ns_i, byval, decl, parent, elem, gci = struct.unpack_from("<iiiiiii", d, base)
        print(f"  [{i}] {read_str(d, s_off, name_i)}::{read_str(d, s_off, ns_i)}")


if __name__ == "__main__":
    main()
