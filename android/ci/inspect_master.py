#!/usr/bin/env python3
"""Download master.mdb.lz4, decompress, list tables and hunt for sequence config."""
import urllib.request, lz4.frame, sqlite3, os, sys, shutil

ROOT = "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Generic"
HASH = "3EQSEFSGIP4UMP5EBDQTJ3QCMVMQ2J4N"
TMP = "master.mdb"

def get(url):
    req = urllib.request.Request(url, headers={"User-Agent": "UnityPlayer/2022.3.62f3"})
    with urllib.request.urlopen(req, timeout=300) as r:
        return r.read()

print("downloading", HASH, flush=True)
raw = get(f"{ROOT}/{HASH[:2]}/{HASH}")
print("raw", len(raw), "bytes", flush=True)
data = lz4.frame.decompress(raw)
print("decompressed", len(data), "bytes", flush=True)
open(TMP, "wb").write(data)

con = sqlite3.connect(TMP)
cur = con.cursor()
cur.execute("SELECT name FROM sqlite_master WHERE type='table' ORDER BY name")
tables = [r[0] for r in cur.fetchall()]
print(f"\ntables: {len(tables)}")
for t in tables:
    print("  " + t)

KEY = ("title", "prolog", "open", "sequence", "movie", "cut", "splash", "logo", "startup", "intro")
print("\n== sequence-ish tables ==")
for t in tables:
    if any(k in t.lower() for k in KEY):
        try:
            cur.execute(f'SELECT COUNT(*) FROM "{t}"')
            n = cur.fetchone()[0]
            cur.execute(f'PRAGMA table_info("{t}")')
            cols = [c[1] for c in cur.fetchall()]
            print(f"  {t}  rows={n}  cols={cols}")
        except Exception as e:
            print(f"  {t}  ERR {e}")
