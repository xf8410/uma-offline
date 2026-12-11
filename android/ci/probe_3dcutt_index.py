#!/usr/bin/env python3
import json, collections, urllib.request

URL = "https://github.com/xf8410/uma-offline/releases/download/android-3dcutt-v1/index.json"

def main():
    req = urllib.request.Request(URL, headers={"User-Agent": "probe"})
    raw = urllib.request.urlopen(req, timeout=300).read()
    print("index bytes:", len(raw))
    d = json.loads(raw)
    fs = d.get("files", [])
    print("files:", len(fs))
    c2 = collections.Counter()
    c3 = collections.Counter()
    for f in fs:
        p = f["path"].split("/")
        c2["/".join(p[:2])] += 1
        if len(p) > 2:
            c3["/".join(p[:3])] += 1
    print()
    print("=== L2 ===")
    for k, v in c2.most_common(15):
        print(f"  {k}  {v}")
    print()
    print("=== L3 (top 30) ===")
    for k, v in c3.most_common(30):
        print(f"  {k}  {v}")
    print()
    print("=== samples ===")
    for f in fs[:10]:
        print(f"  {f[\"path\"]}  {f.get(\"size\")}")

if __name__ == "__main__":
    main()
