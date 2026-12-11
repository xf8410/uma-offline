#!/usr/bin/env python3
"""Dump full Android asset list from uma manifest tree -> assets.json + summary."""
import urllib.request, hashlib, base64, json, sys, os

MANIFEST = "https://prd-storage-app-umamusume.akamaized.net/dl/resources/Manifest"
ROOT_HASH = "ZQFWDCIVBSFX3CQRW6QLC2SY7BCYN6N5"
PLATFORM = os.environ.get("PLATFORM", "Android")

def lz4_frame(data):
    if len(data) < 4 or data[:4] != b'\x04\x22\x4d\x18':
        return data
    try:
        import lz4.frame
        return lz4.frame.decompress(data)
    except ImportError:
        pass
    flg = data[4]; p = 6
    if flg & 0x08: p += 8
    if flg & 0x01: p += 4
    p += 1
    out = bytearray()
    while p + 4 <= len(data):
        sz = int.from_bytes(data[p:p+4], 'little'); p += 4
        last = sz & 0x80000000; n = sz & 0x3FFFFFFF
        if p + n > len(data): break
        out += data[p:p+n]; p += n
        if last: break
    return bytes(out)

def get(h):
    url = f"{MANIFEST}/{h[:2]}/{h}"
    req = urllib.request.Request(url, headers={"User-Agent": "UnityPlayer/2022.3.62f3"})
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=120) as r:
                return lz4_frame(r.read())
        except Exception as e:
            if attempt == 2: raise
            import time; time.sleep(1.5)

def b32sha1(checksum, size, name):
    h = hashlib.sha1()
    h.update(checksum.to_bytes(8, 'big'))
    h.update(size.to_bytes(8, 'big'))
    h.update(name.encode('utf-8'))
    return base64.b32encode(h.digest()).decode().rstrip('=')

def read_vlq(d, off):
    v = 0; c = 0
    while c < 9:
        b = d[off]; off += 1
        v |= (b & 0x7f)
        if not (b & 0x80): return v, off
        v <<= 7; c += 1
    return v, off

def read_unum(d, off, n):
    return int.from_bytes(d[off:off+n], 'big'), off+n

def read_text(d, off):
    s = off
    while off < len(d) and d[off] != 0: off += 1
    return d[s:off].decode('utf-8', 'replace'), off+1

def header(d):
    start = 2
    for c in (2, 4, 0, 6):
        if c + 6 > len(d): continue
        hs = (d[c] << 8) | d[c+1]; rc = d[c+2]
        if hs <= 512 and 0 < rc < 250:
            start = c; break
    off = start
    hsize, off = read_unum(d, off, 2)
    rows, off = read_vlq(d, off)
    maxrow, off = read_vlq(d, off)
    sver, off = read_vlq(d, off)
    scount, off = read_vlq(d, off)
    schemas = []
    for i in range(scount):
        t = d[off]; off += 1
        fix = None
        if t in (33, 49, 65):
            fix, off = read_vlq(d, off)
        schemas.append((t, fix))
    return dict(rows=rows, schemas=schemas, off=off)

def parse_simple(d):
    h = header(d); off = h['off']; out = []
    for i in range(h['rows']):
        nm, off = read_text(d, off)
        size, off = read_vlq(d, off)
        cs, off = read_unum(d, off, 8)
        out.append(dict(name=nm, size=size, hash=b32sha1(cs, size, nm)))
    return out

def parse_full(d):
    h = header(d); off = h['off']; out = []
    for i in range(h['rows']):
        nm, off = read_text(d, off)
        deps, off = read_text(d, off)
        _, off = read_vlq(d, off)   # group
        _, off = read_vlq(d, off)   # priority
        size, off = read_vlq(d, off)
        cs, off = read_unum(d, off, 8)
        _, off = read_unum(d, off, 8)  # key
        out.append(dict(name=nm, deps=deps, size=size, hash=b32sha1(cs, size, nm)))
    return out

def main():
    root = parse_simple(get(ROOT_HASH))
    print("root:", [(r['name'], r['hash']) for r in root])
    plat = next(r for r in root if r['name'] == PLATFORM)
    print(f"platform {PLATFORM}: {plat['hash']}")
    cats = parse_simple(get(plat['hash']))
    print(f"categories: {len(cats)}")
    all_assets = []
    for c in cats:
        try:
            rows = parse_full(get(c['hash']))
            for r in rows:
                r['category'] = c['name']
                all_assets.append(r)
            print(f"  {c['name']:<24} {len(rows):>6}")
        except Exception as e:
            print(f"  {c['name']:<24} FAIL {e}")
    os.makedirs("out", exist_ok=True)
    with open(f"out/{PLATFORM.lower()}_assets.json", "w") as f:
        json.dump(all_assets, f, indent=1)
    total = sum(a['size'] for a in all_assets)
    print(f"\nTOTAL {len(all_assets)} entries, {total/1048576:.1f} MiB")
    # per-category size summary
    from collections import defaultdict
    agg = defaultdict(lambda: [0, 0])
    for a in all_assets:
        agg[a['category']][0] += 1
        agg[a['category']][1] += a['size']
    print("\ncategory sizes:")
    for k, (n, s) in sorted(agg.items(), key=lambda x: -x[1][1]):
        print(f"  {k:<24} {n:>6} files  {s/1048576:>10.1f} MiB")

if __name__ == "__main__":
    main()
