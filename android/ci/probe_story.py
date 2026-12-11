#!/usr/bin/env python3
"""Download one storytimeline bundle, strip XOR, dump its structure."""
import urllib.request, sys, json, struct

H = sys.argv[1] if len(sys.argv) > 1 else "6NMXETGNROCGMT5NYERKYSI6K3KWLEES"
BASE = "https://prd-storage-game-umamusume.akamaized.net/dl/resources/Android/assetbundles"
XOR = bytes([0x53,0x2B,0x46,0x31,0xE4,0xA7,0xB9,0x47,0x3E,0x7C,0xFB])

req = urllib.request.Request(f"{BASE}/{H[:2]}/{H}", headers={"User-Agent": "UnityPlayer/2022.3.62f3"})
with urllib.request.urlopen(req, timeout=120) as r:
    raw = r.read()
print("raw", len(raw), "head", raw[:16])

b = bytearray(raw)
for i in range(256, len(b)):
    b[i] ^= XOR[i % len(XOR)]
b = bytes(b)
print("decrypted head:", b[:16])

# UnityFS 头
print("\n=== UnityFS header ===")
ver = struct.unpack(">I", b[8:12])[0]
p = 12
s1 = b[p:b.index(0, p)].decode("latin1"); p += len(s1) + 1
s2 = b[p:b.index(0, p)].decode("latin1"); p += len(s2) + 1
size = struct.unpack(">q", b[p:p+8])[0]; p += 8
cbi, ubi, flags = struct.unpack(">III", b[p:p+12]); p += 12
print(f"  version={ver} unity={s1} rev={s2}")
print(f"  size={size} compressedBlocksInfo={cbi} uncompressed={ubi} flags={flags:#x} headerEnd={p}")

# 提取可读字符串
print("\n=== 可读字符串（前 40）===")
cur = bytearray()
out = []
for x in b:
    if 0x20 <= x < 0x7f:
        cur.append(x)
    else:
        if len(cur) >= 5:
            out.append(cur.decode())
        cur = bytearray()
if len(cur) >= 5: out.append(cur.decode())
for s in out[:40]:
    print("  " + s[:100])

# 尝试 blocksInfo 解压（flags bit6 = blocksInfo at end, bits0-5 = compression）
print("\n=== blocksInfo ===")
comp = flags & 0x3F
print(f"  compression={comp} (0=none 1=LZMA 2=LZ4 3=LZ4HC)  atEnd={(flags>>6)&1}")
try:
    import lz4.frame
    blob = b[p:p+cbi] if not ((flags >> 6) & 1) else b[-cbi:]
    if comp in (2, 3):
        # LZ4 block（不是 frame）
        import lz4.block
        info = lz4.block.decompress(blob, uncompressed_size=ubi)
    else:
        info = None
    if info:
        print(f"  blocksInfo 解压 {len(info)} 字节")
        print("  head:", info[:32].hex())
        # 解析 block 数量
        if len(info) >= 16:
            hashv = info[0:16].hex()
            n = struct.unpack(">I", info[16:20])[0]
            print(f"  hash={hashv} blocks={n}")
except Exception as e:
    print("  blocksInfo 解压失败:", e)
