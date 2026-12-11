#!/usr/bin/env python3
import os, sys

BASE = bytes([0x53,0x2B,0x46,0x31,0xE4,0xA7,0xB9,0x47,0x3E,0x7C,0xFB])

def collect(*dirs):
    out = []
    for d in dirs:
        for root, _, fs in os.walk(d):
            for f in fs:
                out.append(os.path.join(root, f))
    return sorted(out)

def strings_of(b, minlen=6):
    cur = bytearray()
    res = []
    for x in b:
        if 0x20 <= x < 0x7f:
            cur.append(x)
        else:
            if len(cur) >= minlen:
                res.append(cur.decode("latin1"))
            cur = bytearray()
    if len(cur) >= minlen:
        res.append(cur.decode("latin1"))
    return res

def main():
    dirs = sys.argv[1:] or ["v1", "v200"]
    files = collect(*dirs)
    print("total files:", len(files))
    for p in files:
        b = bytearray(open(p, "rb").read())
        head = bytes(b[:16])
        print()
        print("==", p, len(b), "bytes, head:", head[:8])
        if head[:7] != b"UnityFS":
            print("   not UnityFS; magic:", head[:4])
            continue
        for i in range(256, len(b)):
            b[i] ^= BASE[i % 11]
        print("   decrypted head:", bytes(b[:16]))
        ss = strings_of(b)
        print("   strings:", len(ss))
        keys = [s for s in ss if any(k in s for k in ("Assets/", "pfb_", "bdy", "hds", "skl", "anim", "idle", "chara", "effect", "CAB-"))]
        seen = set()
        for s in keys[:40]:
            if s in seen: continue
            seen.add(s)
            print("    *", s[:110])

if __name__ == "__main__":
    main()
