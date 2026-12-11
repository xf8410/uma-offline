#!/usr/bin/env python3
"""Download uma Android manifest tree; diagnose BSV layout."""
import urllib.request, hashlib, base64, sys

MANIFEST = "https://prd-storage-app-umamusume.akamaized.net/dl/resources/Manifest"
ROOT_HASH = "ZQFWDCIVBSFX3CQRW6QLC2SY7BCYN6N5"

def lz4_frame(data):
    if len(data) < 4 or data[:4] != b'\x04\x22\x4d\x18':
        return data
    try:
        import lz4.frame
        return lz4.frame.decompress(data)
    except Exception:
        pass
    # manual: FLG/BD/HC then blocks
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
    with urllib.request.urlopen(req, timeout=120) as r:
        raw = r.read()
    return lz4_frame(raw)

def b32sha1(checksum, size, name):
    h = hashlib.sha1()
    h.update(checksum.to_bytes(8, 'big'))
    h.update(size.to_bytes(8, 'big'))
    h.update(name.encode('utf-8'))
    return base64.b32encode(h.digest()).decode().rstrip('=')

def read_vlq(d, off):
    v = 0; c = 0
    while c < 9:
        if off >= len(d): raise ValueError("eof")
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
    return dict(start=start, hsize=hsize, rows=rows, maxrow=maxrow,
                sver=sver, scount=scount, schemas=schemas, off=off)

def main():
    print("=== fetch root manifest ===")
    root = get(ROOT_HASH)
    print("root decompressed len:", len(root))
    print("root hex:", root.hex())
    h = header(root)
    print("root header:", h)
    off = h['off']
    print("=== root rows ===")
    for i in range(h['rows']):
        try:
            nm, off = read_text(root, off)
            size, off = read_vlq(root, off)
            cs, off = read_unum(root, off, 8)
            print(f"  {i}: name={nm!r} size={size} cs={cs} hash={b32sha1(cs,size,nm)}")
        except Exception as e:
            print(f"  {i}: ERR {e} off={off}"); break

    print("\n=== fetch Android platform manifest ===")
    andr = get("O2EW4RGJ76C5URHAFNKMTAAF5SXJDDX5")
    print("android decompressed len:", len(andr))
    h2 = header(andr)
    print("android header:", h2)
    print("\n=== android rows (hex around row 5) ===")
    off = h2['off']
    for i in range(h2['rows']):
        st = off
        try:
            nm, off = read_text(andr, off)
            size, off = read_vlq(andr, off)
            cs, off = read_unum(andr, off, 8)
            printable = nm.isascii() and nm.isprintable()
            print(f"  {i}: off={st} name={nm!r} size={size} {'BAD' if not printable else ''}")
            if not printable:
                lo = max(0, st-8); hi = min(len(andr), off+24)
                print(f"      ctx[{lo}:{hi}] = {andr[lo:hi].hex()}")
                break
        except Exception as e:
            print(f"  {i}: ERR {e} off={st}"); break

if __name__ == "__main__":
    main()
