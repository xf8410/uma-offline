#!/usr/bin/env python3
"""Simulate the Unity C# client against a real release:
   derive name (HMAC) -> download -> AES decrypt -> untar -> check UnityFS magic.

This is the same algorithm as UmaCdnClient.cs / UmaCdnClient.kt.
"""
import os, sys, json, hmac, hashlib, base64, struct, urllib.request, io, tarfile

SECRET = os.environ.get("SECRET", "uma-local-cdn-default").encode()
REPO = os.environ.get("REPO", "xf8410/uma-offline")
TAG = os.environ.get("TAG", "cdn-test-v1")
TOKEN = os.environ.get("GH_TOKEN", "")

B32 = "abcdefghijklmnopqrstuvwxyz234567"


def derive_name(logical):
    mac = hmac.new(SECRET, logical.encode(), hashlib.sha256).digest()
    data = mac[:10]
    bits = 0
    val = 0
    out = []
    for b in data:
        val = (val << 8) | b
        bits += 8
        while bits >= 5:
            out.append(B32[(val >> (bits - 5)) & 31])
            bits -= 5
    if bits > 0:
        out.append(B32[(val << (5 - bits)) & 31])
    return "".join(out)


def aes_decrypt(blob, logical):
    from Crypto.Cipher import AES
    from Crypto.Util.Padding import unpad
    key = hashlib.sha256(SECRET + b"|k|" + logical.encode()).digest()
    iv = hashlib.sha256(SECRET + b"|iv|" + logical.encode()).digest()[:16]
    return unpad(AES.new(key, AES.MODE_CBC, iv).decrypt(blob), 16)


def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "UmaCdnClient/1.0"})
    if TOKEN:
        req.add_header("Authorization", "Bearer " + TOKEN)
    with urllib.request.urlopen(req, timeout=180) as r:
        return r.read()


def main():
    print(f"repo={REPO} tag={TAG}")
    meta = json.loads(get(f"https://api.github.com/repos/{REPO}/releases/tags/{TAG}"))
    assets = meta.get("assets", [])
    print(f"assets: {len(assets)}")

    idx = next((a for a in assets if a["name"] == "index.json"), None)
    if idx is None:
        print("WARN: no index.json -> client would fall back to listing assets")
        tars = [a for a in assets if a["name"].endswith(".tar")]
        print(f"  tar volumes via assets: {len(tars)}")
        return

    body = get(idx["browser_download_url"])
    index = json.loads(body)
    volumes = index.get("volumes") or []
    print(f"index.json: encrypted={index.get('encrypted')} volumes={len(volumes)}")
    if not volumes:
        print("WARN: volumes 为空（旧格式 index）")
        return

    v = volumes[0]
    expect = derive_name(v["logical"])
    print(f"logical={v['logical']}  derive={expect}  asset={v['name']}  match={expect + '.dat' == v['name']}")
    url = f"https://github.com/{REPO}/releases/download/{TAG}/{v['name']}"
    blob = get(url)
    print(f"downloaded {len(blob)} bytes")
    plain = aes_decrypt(blob, v["logical"])
    print(f"decrypted {len(plain)} bytes")
    with tarfile.open(fileobj=io.BytesIO(plain)) as tf:
        names = tf.getnames()
        print(f"tar entries: {len(names)} -> {names[:3]}")
        for m in tf.getmembers():
            if m.isfile() and m.size > 0:
                f = tf.extractfile(m)
                head = f.read(16)
                print(f"  {m.name}: {m.size} bytes, head={head[:4]!r}")
                assert head[:8] == b"UnityFS\0", "不是 UnityFS"
                print("  => UnityFS OK")
                break
    print("VERDICT: client protocol OK")


if __name__ == "__main__":
    main()
