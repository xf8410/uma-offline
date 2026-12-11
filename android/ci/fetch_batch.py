#!/usr/bin/env python3
"""Download one batch of uma Android assets, pack into 19MiB tar volumes, emit index.

Env:
  CATEGORIES  comma separated category names (from manifest)
  TAG         release tag to upload into
  PLATFORM    Android/iOS/Windows (default Android)
  VOL_MB      volume size MiB (default 19)
"""
import threading
import os, sys, json, hashlib, base64, tarfile, io, time, urllib.request, urllib.error
from concurrent.futures import ThreadPoolExecutor, as_completed

MANIFEST = "https://prd-storage-app-umamusume.akamaized.net/dl/resources/Manifest"
ASSET_BASE = {
    "Android": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Android/assetbundles",
    "iOS": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/iOS/assetbundles",
    "Windows": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Windows/assetbundles",
}
ROOT_HASH = "ZQFWDCIVBSFX3CQRW6QLC2SY7BCYN6N5"
# 不是所有资源都在 <Platform>/assetbundles 下：movie（以及其他部分分类）在 Generic 下。
GENERIC_BASE = "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Generic"
PLATFORM = os.environ.get("PLATFORM", "Android")
import re as _re
CATEGORIES = [c.strip() for c in _re.split(r"[,+;]", os.environ.get("CATEGORIES", "")) if c.strip()]
# 可选：只看名字匹配该正则的资源（例如 FILTER=prologue_logo 只取启动动画）
FILTER = os.environ.get("FILTER", "").strip()
FILTER_RE = _re.compile(FILTER) if FILTER else None
TAG = os.environ.get("TAG", "android-core-v1")
VOL = int(os.environ.get("VOL_MB") or "19") * 1024 * 1024
OUT = "out"
UA = {"User-Agent": "UnityPlayer/2022.3.62f3"}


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


_local = threading.local()
def _sess():
    if not hasattr(_local, "s"):
        import requests
        _local.s = requests.Session()
        _local.s.headers.update(UA)
    return _local.s


def get(url, retries=4, timeout=120):
    for a in range(retries):
        try:
            r = _sess().get(url, timeout=timeout)
            r.raise_for_status()
            return r.content
        except Exception:
            if a == retries - 1: raise
            time.sleep(1.0 * (a + 1))


def get_manifest(h):
    return lz4_frame(get(f"{MANIFEST}/{h[:2]}/{h}"))


def b32sha1(cs, size, name):
    h = hashlib.sha1()
    h.update(cs.to_bytes(8, 'big')); h.update(size.to_bytes(8, 'big'))
    h.update(name.encode())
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
        if c + 6 <= len(d):
            hs = (d[c] << 8) | d[c+1]; rc = d[c+2]
            if hs <= 512 and 0 < rc < 250:
                start = c; break
    off = start
    _, off = read_unum(d, off, 2)
    rows, off = read_vlq(d, off)
    _, off = read_vlq(d, off)
    _, off = read_vlq(d, off)
    sc = read_vlq(d, off)[0]; off += 0
    # sc was consumed by first element? redo properly
    off = start
    _, off = read_unum(d, off, 2)
    rows, off = read_vlq(d, off)
    _, off = read_vlq(d, off)
    _, off = read_vlq(d, off)
    scount, off = read_vlq(d, off)
    for i in range(scount):
        t = d[off]; off += 1
        if t in (33, 49, 65):
            _, off = read_vlq(d, off)
    return rows, off


def parse_simple(d):
    rows, off = header(d); out = []
    for _ in range(rows):
        nm, off = read_text(d, off)
        size, off = read_vlq(d, off)
        cs, off = read_unum(d, off, 8)
        out.append(dict(name=nm, size=size, hash=b32sha1(cs, size, nm)))
    return out


def parse_full(d):
    rows, off = header(d); out = []
    for _ in range(rows):
        nm, off = read_text(d, off)
        deps, off = read_text(d, off)
        _, off = read_vlq(d, off)
        _, off = read_vlq(d, off)
        size, off = read_vlq(d, off)
        cs, off = read_unum(d, off, 8)
        _, off = read_unum(d, off, 8)
        out.append(dict(name=nm, deps=deps, size=size, hash=b32sha1(cs, size, nm)))
    return out


def main():
    print(f"platform={PLATFORM} categories={CATEGORIES} tag={TAG} vol={VOL//1048576}MiB", flush=True)
    root = parse_simple(get_manifest(ROOT_HASH))
    plat = next(r for r in root if r['name'] == PLATFORM)
    cats = parse_simple(get_manifest(plat['hash']))
    want = {c['name']: c for c in cats if c['name'] in CATEGORIES}
    missing = [c for c in CATEGORIES if c not in want]
    if missing:
        print("WARN unknown categories:", missing, flush=True)
    print("selected:", list(want), flush=True)

    assets = []
    for name, c in want.items():
        rows = parse_full(get_manifest(c['hash']))
        for r in rows:
            r['category'] = name
            assets.append(r)
        print(f"  {name:<20} {len(rows):>6} entries", flush=True)
    if FILTER_RE is not None:
        _before = len(assets)
        assets = [a for a in assets if FILTER_RE.search(a["name"])]
        print(f"FILTER {FILTER!r}: {_before} -> {len(assets)} entries", flush=True)
    big = sorted(assets, key=lambda x: -x["size"])[:10]
    print("largest files:", [(a["name"][-40:], round(a["size"]/1048576,2)) for a in big], flush=True)
    over = [a for a in assets if a["size"] > VOL]
    if over:
        print(f"WARN {len(over)} files exceed volume size {VOL//1048576}MiB", flush=True)
        for a in over[:10]: print("   ", a["name"], round(a["size"]/1048576,2), "MiB", flush=True)
    if os.environ.get("DRY_RUN") == "1":
        _tot = sum(a["size"] for a in assets) / 1048576
        print("DRY_RUN: %d entries, %.1f MiB" % (len(assets), _tot), flush=True)
        from collections import Counter as _C
        pref = _C()
        for a in assets:
            parts = a["name"].split("/")
            key = "/".join(parts[:2]) if len(parts) > 1 else parts[0]
            pref[key] += 1
        sizes = {}
        for a in assets:
            parts = a["name"].split("/")
            key = "/".join(parts[:2]) if len(parts) > 1 else parts[0]
            sizes[key] = sizes.get(key, 0) + a["size"]
        for k, v in sorted(pref.items(), key=lambda x: -x[1])[:40]:
            print("  %-40s %6d files %9.1f MiB" % (k, v, sizes.get(k, 0)/1048576), flush=True)
        return
    total = sum(a['size'] for a in assets)
    print(f"TOTAL {len(assets)} files {total/1048576:.1f} MiB", flush=True)

    os.makedirs(f"{OUT}/files", exist_ok=True)
    base = ASSET_BASE[PLATFORM]
    done = [0]; failed = []

    def dl(a):
        url = f"{base}/{a['hash'][:2]}/{a['hash']}"
        # movie 等分类不在 <Platform>/assetbundles 下，404 时改从 Generic 取
        alt_url = f"{GENERIC_BASE}/{a['hash'][:2]}/{a['hash']}"
        p = os.path.join(OUT, "files", a['name'])
        os.makedirs(os.path.dirname(p), exist_ok=True)
        try:
            try:
                data = get(url)
            except Exception:
                data = get(alt_url)
            if len(data) != a['size']:
                raise ValueError(f"size {len(data)} != {a['size']}")
            with open(p, 'wb') as f:
                f.write(data)
            done[0] += 1
            if done[0] % 200 == 0:
                print(f"  downloaded {done[0]}/{len(assets)}", flush=True)
        except Exception as e:
            failed.append((a['name'], str(e)))

    with ThreadPoolExecutor(max_workers=16) as ex:
        futs = [ex.submit(dl, a) for a in assets]
        for f in as_completed(futs):
            f.result()
    print(f"downloaded ok={len(assets)-len(failed)} fail={len(failed)}", flush=True)
    for n, e in failed[:10]:
        print("  FAIL", n, e, flush=True)
    if failed:
        print("PARTIAL: some files failed", flush=True)

    # pack volumes
    os.makedirs(f"{OUT}/vols", exist_ok=True)
    vols = []
    cur = None; cur_size = 0; idx = 0
    def new_vol(cat):
        nonlocal cur, cur_size, idx
        if cur: cur.close()
        idx += 1
        name = f"{OUT}/vols/{cat}-part{idx:04d}.tar"
        cur = tarfile.open(name, "w")
        cur_size = 0
        vols.append(dict(name=os.path.basename(name), cat=cat))
        return cur
    # group by category for clean volume naming
    from collections import defaultdict
    bycat = defaultdict(list)
    for a in assets:
        if any(a['name'] == f[0] for f in failed): continue
        bycat[a['category']].append(a)
    idx = 0
    for cat in sorted(bycat):
        cur = None; cur_size = 0
        for a in bycat[cat]:
            p = os.path.join(OUT, "files", a['name'])
            if not os.path.exists(p): continue
            sz = os.path.getsize(p)
            if cur is None or cur_size + sz > VOL:
                cur = new_vol(cat); cur_size = 0
            cur.add(p, arcname=a['name'])
            cur_size += sz
        if cur: cur.close()
    print(f"volumes: {len(vols)}", flush=True)

    index = [dict(path=a['name'], hash=a['hash'], size=a['size'], category=a['category']) for a in assets]
    with open(f"{OUT}/index.json", "w") as f:
        json.dump(dict(platform=PLATFORM, categories=CATEGORIES, files=index), f)
    with open(f"{OUT}/volumes.json", "w") as f:
        json.dump(vols, f)
    tot = sum(os.path.getsize(f"{OUT}/vols/{v['name']}") for v in vols)
    print(f"packed {tot/1048576:.1f} MiB in {len(vols)} volumes", flush=True)

    # upload to release via gh
    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if repo and vols:
        os.system(f'gh release view {TAG} --repo {repo} >/dev/null 2>&1 || '
                  f'gh release create {TAG} --repo {repo} --title "{TAG}" --notes "uma {PLATFORM} assets batch: {",".join(CATEGORIES)}"')
        files = " ".join(f'{OUT}/vols/{v["name"]}' for v in vols)
        # chunk to avoid arg limit
        chunk, batch = [], []
        for v in vols:
            batch.append(f'{OUT}/vols/{v["name"]}')
            if len(batch) >= 25:
                r = os.system(f'gh release upload {TAG} --repo {repo} --clobber ' + " ".join(batch))
                print(f"upload batch {len(chunk)+1} rc={r}", flush=True)
                batch = []
        if batch:
            r = os.system(f'gh release upload {TAG} --repo {repo} --clobber ' + " ".join(batch))
            print(f"upload final rc={r}", flush=True)
        r = os.system(f'gh release upload {TAG} --repo {repo} --clobber {OUT}/index.json {OUT}/volumes.json')
        print(f"upload index rc={r}", flush=True)


if __name__ == "__main__":
    main()
