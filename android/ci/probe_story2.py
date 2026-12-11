#!/usr/bin/env python3
"""Fetch story manifest, find the target entry, print its `e` key, try AES/XOR decrypt."""
import urllib.request, sys, json, struct, hashlib, base64

TARGET_HASH = "6NMXETGNROCGMT5NYERKYSI6K3KWLEES"
MANIFEST = "https://prd-storage-app-umamusume.akamaized.net/dl/resources/Manifest"
ROOT = "ZQFWDCIVBSFX3CQRW6QLC2SY7BCYN6N5"
B32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
XOR = bytes([0x53,0x2B,0x46,0x31,0xE4,0xA7,0xB9,0x47,0x3E,0x7C,0xFB])


def b32(b):
    bits = val = 0; o = []
    for x in b:
        val = (val << 8) | x; bits += 8
        while bits >= 5:
            o.append(B32[(val >> (bits-5)) & 31]); bits -= 5
    if bits: o.append(B32[(val << (5-bits)) & 31])
    return "".join(o)


def hname(cs, size, name):
    return b32(hashlib.sha1(struct.pack(">QQ", cs, size) + name.encode()).digest())


def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "UnityPlayer/2022.3.62f3"})
    with urllib.request.urlopen(req, timeout=180) as r:
        return r.read()


def lz4f(d):
    import lz4.frame
    return lz4.frame.decompress(d)


def read_vlq(d, off):
    v = 0; c = 0
    while c < 9:
        b = d[off]; off += 1
        v |= b & 0x7F
        if not (b & 0x80): return v, off
        v <<= 7; c += 1
    return v, off


def hdr(d):
    start = 2
    for c in (2, 4, 0, 6):
        if c + 6 <= len(d):
            hs = (d[c] << 8) | d[c+1]; rc = d[c+2]
            if hs <= 512 and 0 < rc < 250:
                start = c; break
    off = start + 2
    rows, off = read_vlq(d, off)
    _, off = read_vlq(d, off); _, off = read_vlq(d, off)
    sc, off = read_vlq(d, off)
    for _ in range(sc):
        t = d[off]; off += 1
        if t in (33, 49, 65): _, off = read_vlq(d, off)
    return rows, off


def rt(d, off):
    s = off
    while off < len(d) and d[off] != 0: off += 1
    return d[s:off].decode("utf-8", "replace"), off + 1


def simple(d):
    rows, off = hdr(d); out = []
    for _ in range(rows):
        nm, off = rt(d, off)
        size, off = read_vlq(d, off)
        cs = int.from_bytes(d[off:off+8], "big"); off += 8
        out.append(dict(name=nm, size=size, checksum=cs, hash=hname(cs, size, nm)))
    return out


def full(d):
    rows, off = hdr(d); out = []
    for _ in range(rows):
        nm, off = rt(d, off)
        deps, off = rt(d, off)
        _, off = read_vlq(d, off); _, off = read_vlq(d, off)
        size, off = read_vlq(d, off)
        cs = int.from_bytes(d[off:off+8], "big"); off += 8
        key = int.from_bytes(d[off:off+8], "big"); off += 8
        out.append(dict(name=nm, size=size, checksum=cs, key=key, hash=hname(cs, size, nm)))
    return out


root = simple(lz4f(get(f"{MANIFEST}/{ROOT[:2]}/{ROOT}")))
print("root:", [(r["name"], r["hash"]) for r in root])
plat = next(r for r in root if r["name"] == "Android")
cats = simple(lz4f(get(f"{MANIFEST}/{plat['hash'][:2]}/{plat['hash']}")))
print("categories:", len(cats))
story = next(c for c in cats if c["name"] == "story")
rows = full(lz4f(get(f"{MANIFEST}/{story['hash'][:2]}/{story['hash']}")))
print("story entries:", len(rows))
tgt = next((r for r in rows if r["hash"] == TARGET_HASH), None)
if not tgt:
    print("target not found; sample:", rows[0])
else:
    print("TARGET:", json.dumps(tgt, ensure_ascii=False, default=str))
    print(f"  key(hex) = {tgt['key']:016x}")
