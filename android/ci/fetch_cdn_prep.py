#!/usr/bin/env python3
"""Download uma assets -> strip the 256-byte XOR layer -> AES-encrypt -> random
name -> 19 MiB tar volumes -> upload to a GitHub release.

The client only has to: download volumes -> AES-decrypt -> untar -> LoadFromMemory.

Env:
  CATEGORIES  comma/+ separated category names
  FILTER      optional regex on asset name
  TAG         release tag
  PLATFORM    Android/iOS/Windows (default Android)
  SECRET      obfuscation key (client must use the same)
  VOL_MB      volume size (default 19)
"""
import os, sys, json, struct, hashlib, hmac, base64, tarfile, time, urllib.request, re as _re
from concurrent.futures import ThreadPoolExecutor, as_completed

MANIFEST = "https://prd-storage-app-umamusume.akamaized.net/dl/resources/Manifest"
ASSET = {
    "Android": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Android/assetbundles",
    "iOS": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/iOS/assetbundles",
    "Windows": "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Windows/assetbundles",
}
GENERIC = "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Generic"
ROOT_HASH = "ZQFWDCIVBSFX3CQRW6QLC2SY7BCYN6N5"
PLATFORM = os.environ.get("PLATFORM", "Android")
CATEGORIES = [c.strip() for c in _re.split(r"[,+;]", os.environ.get("CATEGORIES", "")) if c.strip()]
FILTER = os.environ.get("FILTER", "").strip()
FILTER_RE = _re.compile(FILTER) if FILTER else None
TAG = os.environ.get("TAG", "cdn-v1")
SECRET = os.environ.get("SECRET", "uma-local-cdn-default").encode()
VOL = int(os.environ.get("VOL_MB", "19")) * 1024 * 1024
OUT = "out"
UA = {"User-Agent": "UnityPlayer/2022.3.62f3"}

# bundle 的传输层加密：前 256 字节明文，之后逐字节 XOR 这个 11 字节表
XOR_BASE = bytes([0x53, 0x2B, 0x46, 0x31, 0xE4, 0xA7, 0xB9, 0x47, 0x3E, 0x7C, 0xFB])


def strip_xor(data):
    if len(data) <= 256:
        return data
    b = bytearray(data)
    for i in range(256, len(b)):
        b[i] ^= XOR_BASE[i % len(XOR_BASE)]
    return bytes(b)


def derive_name(logical):
    d = hmac.new(SECRET, logical.encode(), hashlib.sha256).digest()
    return base64.b32encode(d[:10]).decode().rstrip("=").lower()


def aes_key_iv(logical):
    k = hashlib.sha256(SECRET + b"|k|" + logical.encode()).digest()
    iv = hashlib.sha256(SECRET + b"|iv|" + logical.encode()).digest()[:16]
    return k, iv


def enc(data, logical):
    from Crypto.Cipher import AES
    from Crypto.Util.Padding import pad
    k, iv = aes_key_iv(logical)
    return AES.new(k, AES.MODE_CBC, iv).encrypt(pad(data, 16))


def get(url, tries=4, timeout=180):
    for a in range(tries):
        try:
            req = urllib.request.Request(url, headers=UA)
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return r.read()
        except Exception:
            if a == tries - 1:
                raise
            time.sleep(1.5 * (a + 1))


def lz4_frame(data):
    if len(data) < 4 or data[:4] != b"\x04\x22\x4d\x18":
        return data
    import lz4.frame
    return lz4.frame.decompress(data)


def get_manifest(h):
    return lz4_frame(get("%s/%s/%s" % (MANIFEST, h[:2], h)))


def b32sha1(cs, size, name):
    h = hashlib.sha1()
    h.update(cs.to_bytes(8, "big"))
    h.update(size.to_bytes(8, "big"))
    h.update(name.encode())
    return base64.b32encode(h.digest()).decode().rstrip("=")


def read_vlq(d, off):
    v = 0
    c = 0
    while c < 9:
        b = d[off]
        off += 1
        v |= b & 0x7F
        if not (b & 0x80):
            return v, off
        v <<= 7
        c += 1
    return v, off


def header(d):
    start = 2
    for c in (2, 4, 0, 6):
        if c + 6 <= len(d):
            hs = (d[c] << 8) | d[c + 1]
            rc = d[c + 2]
            if hs <= 512 and 0 < rc < 250:
                start = c
                break
    off = start
    off += 2
    rows, off = read_vlq(d, off)
    _, off = read_vlq(d, off)
    _, off = read_vlq(d, off)
    sc, off = read_vlq(d, off)
    for _ in range(sc):
        t = d[off]
        off += 1
        if t in (33, 49, 65):
            _, off = read_vlq(d, off)
    return rows, off


def read_text(d, off):
    s = off
    while off < len(d) and d[off] != 0:
        off += 1
    return d[s:off].decode("utf-8", "replace"), off + 1


def parse_simple(d):
    rows, off = header(d)
    out = []
    for _ in range(rows):
        nm, off = read_text(d, off)
        size, off = read_vlq(d, off)
        cs = int.from_bytes(d[off:off+8], "big")
        off += 8
        out.append(dict(name=nm, size=size, hash=b32sha1(cs, size, nm)))
    return out


def parse_full(d):
    rows, off = header(d)
    out = []
    for _ in range(rows):
        nm, off = read_text(d, off)
        deps, off = read_text(d, off)
        _, off = read_vlq(d, off)
        _, off = read_vlq(d, off)
        size, off = read_vlq(d, off)
        cs = int.from_bytes(d[off:off+8], "big")
        off += 8
        off += 8
        out.append(dict(name=nm, deps=deps, size=size, hash=b32sha1(cs, size, nm)))
    return out


def main():
    print("platform=%s cats=%s tag=%s filter=%r" % (PLATFORM, CATEGORIES, TAG, FILTER), flush=True)
    root = parse_simple(get_manifest(ROOT_HASH))
    plat = next(r for r in root if r["name"] == PLATFORM)
    cats = parse_simple(get_manifest(plat["hash"]))
    want = {c["name"]: c for c in cats if c["name"] in CATEGORIES}
    print("selected:", list(want), flush=True)

    assets = []
    for name, c in want.items():
        rows = parse_full(get_manifest(c["hash"]))
        for r in rows:
            r["category"] = name
            assets.append(r)
        print("  %-20s %6d entries" % (name, len(rows)), flush=True)
    if FILTER_RE:
        before = len(assets)
        assets = [a for a in assets if FILTER_RE.search(a["name"])]
        print("FILTER %r: %d -> %d" % (FILTER, before, len(assets)), flush=True)
    total = sum(a["size"] for a in assets)
    print("TOTAL %d files %.1f MiB" % (len(assets), total / 1048576), flush=True)

    os.makedirs(OUT + "/files", exist_ok=True)
    base = ASSET[PLATFORM]
    done = [0]
    failed = []

    def dl(a):
        p = os.path.join(OUT, "files", a["name"])
        os.makedirs(os.path.dirname(p), exist_ok=True)
        try:
            try:
                data = get("%s/%s/%s" % (base, a["hash"][:2], a["hash"]))
            except Exception:
                data = get("%s/%s/%s" % (GENERIC, a["hash"][:2], a["hash"]))
            if len(data) != a["size"]:
                raise ValueError("size %d != %d" % (len(data), a["size"]))
            with open(p, "wb") as f:
                f.write(data)
            done[0] += 1
            if done[0] % 500 == 0:
                print("  %d/%d" % (done[0], len(assets)), flush=True)
        except Exception as e:
            failed.append((a["name"], str(e)))

    with ThreadPoolExecutor(max_workers=16) as ex:
        for f in as_completed([ex.submit(dl, a) for a in assets]):
            f.result()
    print("downloaded ok=%d fail=%d" % (len(assets) - len(failed), len(failed)), flush=True)

    # 解 XOR -> 明文 bundle，再 AES 加密后打进 tar 卷
    os.makedirs(OUT + "/cdn", exist_ok=True)
    from collections import defaultdict
    bycat = defaultdict(list)
    failset = {f[0] for f in failed}
    for a in assets:
        if a["name"] not in failset:
            bycat[a["category"]].append(a)

    index = []
    seq = 0
    for cat in sorted(bycat):
        cur = None
        cur_size = 0
        members = []

        def flush_vol():
            nonlocal cur, cur_size, members, seq
            if cur is None:
                return
            cur.close()
            raw_path = cur.name
            raw = open(raw_path, "rb").read()
            os.remove(raw_path)
            logical = "%s-%04d" % (cat, seq)
            blob = enc(raw, logical)
            name = derive_name(logical) + ".dat"
            with open(os.path.join(OUT, "cdn", name), "wb") as f:
                f.write(blob)
            index.append(dict(name=name, logical=logical, category=cat,
                              files=members, plain=len(raw), cipher=len(blob)))
            print("  vol %s <- %s %.1fMiB" % (name, logical, len(raw) / 1048576), flush=True)
            cur = None
            cur_size = 0
            members = []

        for a in bycat[cat]:
            src = os.path.join(OUT, "files", a["name"])
            if not os.path.exists(src):
                continue
            plain = strip_xor(open(src, "rb").read())
            os.remove(src)
            tmp = os.path.join(OUT, "tmp_%s.bin" % (seq,))
            with open(tmp, "wb") as f:
                f.write(plain)
            sz = len(plain)
            if cur is None or cur_size + sz > VOL:
                flush_vol()
                seq += 1
                cur = tarfile.open(os.path.join(OUT, "vol_%s_%04d.tar" % (cat, seq)), "w")
            cur.add(tmp, arcname=a["name"])
            members.append(a["name"])
            cur_size += sz
            os.remove(tmp)
        if cur is not None:
            flush_vol()

    with open(os.path.join(OUT, "cdn", "index.json"), "w") as f:
        json.dump(dict(platform=PLATFORM, categories=CATEGORIES,
                       algo="aes-256-cbc", volumes=index), f)
    print("volumes=%d" % len(index), flush=True)

    repo = os.environ.get("GITHUB_REPOSITORY", "")
    if repo and index:
        os.system('gh release view %s --repo %s >/dev/null 2>&1 || gh release create %s --repo %s --title "%s" --notes "cdn batch: %s"' % (TAG, repo, TAG, repo, TAG, ",".join(CATEGORIES)))
        batch = []
        for v in index:
            batch.append(os.path.join(OUT, "cdn", v["name"]))
            if len(batch) >= 25:
                print("upload rc=", os.system("gh release upload %s --repo %s --clobber %s" % (TAG, repo, " ".join(batch))), flush=True)
                batch = []
        if batch:
            print("upload rc=", os.system("gh release upload %s --repo %s --clobber %s" % (TAG, repo, " ".join(batch))), flush=True)
        print("index rc=", os.system("gh release upload %s --repo %s --clobber %s/cdn/index.json" % (TAG, repo, OUT)), flush=True)


if __name__ == "__main__":
    main()
