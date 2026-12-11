#!/usr/bin/env python3
"""Client side: pull obfuscated CDN volumes from a GitHub release and restore the
original asset tree.

Usage:
  python3 client_pull.py <owner/repo> <tag> <out_dir>

Env: SECRET must match the fetcher.
"""
import os, sys, json, hashlib, hmac, base64, subprocess, tarfile, io

SECRET = os.environ.get("SECRET", "uma-local-cdn-default").encode()


def derive_name(logical):
    d = hmac.new(SECRET, logical.encode(), hashlib.sha256).digest()
    return base64.b32encode(d[:10]).decode().rstrip("=").lower()


def aes_key_iv(logical):
    k = hashlib.sha256(SECRET + b"|k|" + logical.encode()).digest()
    iv = hashlib.sha256(SECRET + b"|iv|" + logical.encode()).digest()[:16]
    return k, iv


def dec(data, logical):
    try:
        from Crypto.Cipher import AES
        from Crypto.Util.Padding import unpad
    except ImportError:
        k = hashlib.sha256(SECRET + b"|x|" + logical.encode()).digest()
        out = bytearray(data)
        for i in range(len(out)):
            out[i] ^= k[i % 32]
        return bytes(out)
    k, iv = aes_key_iv(logical)
    c = AES.new(k, AES.MODE_CBC, iv)
    return unpad(c.decrypt(data), 16)


def main():
    repo, tag, outdir = sys.argv[1], sys.argv[2], sys.argv[3]
    os.makedirs(outdir, exist_ok=True)
    dl = os.path.join(outdir, "_vols")
    os.makedirs(dl, exist_ok=True)

    # download all assets of the release
    r = subprocess.run(["gh", "release", "view", tag, "--repo", repo,
                        "--json", "assets", "-q", ".assets[].name"],
                       capture_output=True, text=True)
    names = [n for n in r.stdout.split() if n]
    print(f"release {tag}: {len(names)} assets")
    for n in names:
        p = os.path.join(dl, n)
        if os.path.exists(p):
            continue
        subprocess.run(["gh", "release", "download", tag, "--repo", repo,
                        "--pattern", n, "--dir", dl, "--clobber"], check=True)
    print("downloaded all volumes")

    idx_path = os.path.join(dl, "index.json")
    if not os.path.exists(idx_path):
        print("index.json missing"); return
    idx = json.load(open(idx_path))
    total = 0
    for v in idx["volumes"]:
        p = os.path.join(dl, v["name"])
        raw = dec(open(p, "rb").read(), v["logical"])
        with tarfile.open(fileobj=io.BytesIO(raw)) as tf:
            tf.extractall(outdir)
        total += len(v["files"])
        print(f"  {v['logical']:<24} {len(v['files']):>5} files")
    print(f"restored {total} files -> {outdir}")


if __name__ == "__main__":
    main()
