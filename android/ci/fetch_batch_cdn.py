#!/usr/bin/env python3
"""CDN-oriented fetcher: download uma assets, pack 19MiB volumes, ENCRYPT + OBFUSCATE names.

Env:
  CATEGORIES  comma/+ separated category names
  TAG         release tag
  PLATFORM    Android/iOS/Windows
  SECRET      shared obfuscation key (client must use the same)
  VOL_MB      volume size (default 19)
"""
import threading
import os, sys, json, hashlib, hmac, base64, tarfile, time, urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
import re as _re

MANIFEST = "https://prd-storage-app-umamusume.akamaized.net/dl/resources/Manifest"
ASSET_BASE = {
    "Android": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Android/assetbundles",
    "iOS": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/iOS/assetbundles",
    "Windows": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Windows/assetbundles",
}
ROOT_HASH = "ZQFWDCIVBSFX3CQRW6QLC2SY7BCYN6N5"
PLATFORM = os.environ.get("PLATFORM", "Android")
CATEGORIES = [c.strip() for c in _re.split(r"[,+;]", os.environ.get("CATEGORIES", "")) if c.strip()]
TAG = os.environ.get("TAG", "cdn-core-v1")
SECRET = os.environ.get("SECRET", "uma-local-cdn-default").encode()
VOL = int(os.environ.get("VOL_MB", "19")) * 1024 * 1024
OUT = "out"
UA = {"User-Agent": "UnityPlayer/2022.3.62f3"}


def derive_name(logical):
    d = hmac.new(SECRET, logical.encode(), hashlib.sha256).digest()
    return base64.b32encode(d[:10]).decode().rstrip("=").lower()


def aes_key_iv(logical):
    k = hashlib.sha256(SECRET + b"|k|" + logical.encode()).digest()
    iv = hashlib.sha256(SECRET + b"|iv|" + logical.encode()).digest()[:16]
    return k, iv


def enc(data, logical):
    try:
        from Crypto.Cipher import AES
        from Crypto.Util.Padding import pad
    except ImportError:
        # fallback: keystream xor (still hides UnityFS magic)
        k = hashlib.sha256(SECRET + b"|x|" + logical.encode()).digest()
        out = bytearray(data)
        for i in range(len(out)):
            out[i] ^= k[i % 32]
        return bytes(out)
    k, iv = aes_key_iv(logical)
    c = AES.new(k, AES.MODE_CBC, iv)
    return c.encrypt(pad(data, 16))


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
    sc, off = read_vlq(d, off)
    for _ in range(sc):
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
    print(f"platform={PLATFORM} cats={CATEGORIES} tag={TAG} vol={VOL//1048576}MiB", flush=True)
    root = parse_simple(get_manifest(ROOT_HASH))
    plat = next(r for r in root if r['name'] == PLATFORM)
    cats = parse_simple(get_manifest(plat['hash']))
    want = {c['name']: c for c in cats if c['name'] in CATEGORIES}
    assets = []
    for name, c in want.items():
        rows = parse_full(get_manifest(c['hash']))
        for r in rows:
            r['category'] = name
            assets.append(r)
        print(f"  {name:<20} {len(rows):>6}", flush=True)
    total = sum(a['size'] for a in assets)
    print(f"TOTAL {len(assets)} files {total/1048576:.1f} MiB", flush=True)

    os.makedirs(f"{OUT}/files", exist_ok=True)
    base = ASSET_BASE[PLATFORM]
    done = [0]; failed = []

    def dl(a):
        url = f"{base}/{a['hash'][:2]}/{a['hash']}"
        p = os.path.join(OUT, "files", a['name'])
        os.makedirs(os.path.dirname(p), exist_ok=True)
        try:
            data = get(url)
            if len(data) != a['size']:
                raise ValueError(f"size {len(data)}!={a['size']}")
            with open(p, 'wb') as f:
                f.write(data)
            done[0] += 1
            if done[0] % 500 == 0:
                print(f"  downloaded {done[0]}/{len(assets)}", flush=True)
        except Exception as e:
            failed.append((a['name'], str(e)))

    with ThreadPoolExecutor(max_workers=16) as ex:
        for f in as_completed([ex.submit(dl, a) for a in assets]):
            f.result()
    print(f"downloaded ok={len(assets)-len(failed)} fail={len(failed)}", flush=True)

    os.makedirs(f"{OUT}/cdn", exist_ok=True)
    from collections import defaultdict
    bycat = defaultdict(list)
    failset = {f[0] for f in failed}
    for a in assets:
        if a['name'] not in failset:
            bycat[a['category']].append(a)

    index = []
    seq = 0
    for cat in sorted(bycat):
        cur = None; cur_size = 0; members = []
        def flush_vol():
            nonlocal cur, cur_size, members, seq
            if cur is None: return
            cur.close()
            raw_path = f"{OUT}/tmp_vol.tar"
            os.replace(cur.name, raw_path)
            raw = open(raw_path, 'rb').read()
            logical = f"{cat}-{seq:04d}"
            enc_blob = enc(raw, logical)
            name = derive_name(logical) + ".dat"
            with open(f"{OUT}/cdn/{name}", 'wb') as f:
                f.write(enc_blob)
            index.append(dict(name=name, logical=logical, category=cat,
                              files=members, plain=len(raw), cipher=len(enc_blob)))
            print(f"  vol {name} <- {logical} {len(raw)/1048576:.1f}MiB", flush=True)
            os.remove(raw_path)
            cur = None; cur_size = 0; members = []
        for a in bycat[cat]:
            p = os.path.join(OUT, "files", a['name'])
            if not os.path.exists(p): continue
            sz = os.path.getsize(p)
            if cur is None or cur_size + sz > VOL:
                flush_vol()
                seq += 1
                cur = tarfile.open(f"{OUT}/tmp_{cat}_{seq}.tar", "w")
            cur.add(p, arcname=a['name'])
            members.append(a['name'])
            cur_size += sz
        if cur is not None:
            flush_vol()

    # final flush whatever remains
    with open(f"{OUT}/cdn/index.json", "w") as f:
        json.dump(dict(platform=PLATFORM, categories=CATEGORIES,
                       algo="aes-256-cbc/keystream", volumes=index), f)
    print(f"volumes={len(index)}", flush=True)

    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if repo and index:
        os.system(f'gh release view {TAG} --repo {repo} >/dev/null 2>&1 || '
                  f'gh release create {TAG} --repo {repo} --title "{TAG}" --notes "obfuscated CDN batch: {",".join(CATEGORIES)}"')
        batch = []
        for v in index:
            batch.append(f"{OUT}/cdn/{v['name']}")
            if len(batch) >= 25:
                print("upload rc=", os.system(f'gh release upload {TAG} --repo {repo} --clobber ' + " ".join(batch)), flush=True)
                batch = []
        if batch:
            print("upload rc=", os.system(f'gh release upload {TAG} --repo {repo} --clobber ' + " ".join(batch)), flush=True)
        print("index rc=", os.system(f'gh release upload {TAG} --repo {repo} --clobber {OUT}/cdn/index.json'), flush=True)


if __name__ == "__main__":
    main()
