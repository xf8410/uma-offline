#!/usr/bin/env python3
"""Deep inspect: which category holds full chara body/head models."""
import json, os, urllib.request, collections, tarfile, io, sys

REL = "https://github.com/xf8410/uma-offline/releases/download/"
BASE = bytes([0x53,0x2B,0x46,0x31,0xE4,0xA7,0xB9,0x47,0x3E,0x7C,0xFB])


def get(url, timeout=300):
    req = urllib.request.Request(url, headers={"User-Agent": "probe"})
    return urllib.request.urlopen(req, timeout=timeout).read()


def xdec(b):
    o = bytearray(b)
    for i in range(256, len(o)):
        o[i] ^= BASE[i % 11]
    return bytes(o)


def strings_of(b, minlen=6):
    cur = bytearray()
    out = []
    for x in b:
        if 0x20 <= x < 0x7f:
            cur.append(x)
        else:
            if len(cur) >= minlen:
                out.append(cur.decode("latin1"))
            cur = bytearray()
    return out


def scan_index(tag):
    print("=" * 20, tag, "index", "=" * 20, flush=True)
    try:
        raw = get(REL + tag + "/index.json")
    except Exception as e:
        print("  index fetch failed:", e)
        return
    print("  bytes:", len(raw))
    d = json.loads(raw)
    fs = d.get("files") or []
    print("  files:", len(fs))
    c1 = collections.Counter()
    c2 = collections.Counter()
    c3 = collections.Counter()
    for f in fs:
        p = f["path"].split("/")
        c1[p[0]] += 1
        c2["/".join(p[:2])] += 1
        if len(p) > 2:
            c3["/".join(p[:3])] += 1
    print("  --- L1 ---")
    for k, v in c1.most_common(15):
        print(f"    {k:<28} {v}")
    print("  --- L2 ---")
    for k, v in c2.most_common(20):
        print(f"    {k:<40} {v}")
    print("  --- L3 ---")
    for k, v in c3.most_common(30):
        print(f"    {k:<52} {v}")
    # 关键：找 body / head / skl
    print("  --- keyword hits ---")
    for kw in ("/body/", "/head/", "/skl/", "pfb_bdy", "pfb_hds", "chara/body", "chara/head", "anim_idle", "_idle"):
        n = sum(1 for f in fs if kw in f["path"])
        print(f"    {kw:<16} {n}")
    print("  --- samples with bdy/hds ---")
    hits = [f["path"] for f in fs if "bdy" in f["path"] or "hds" in f["path"]]
    for s in hits[:20]:
        print("    ", s)


def main():
    for tag in sys.argv[1:] or ["android-3dcutt-v1", "android-chara-v1", "android-misc-v1"]:
        scan_index(tag)


if __name__ == "__main__":
    main()
