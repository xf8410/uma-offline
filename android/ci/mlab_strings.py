#!/usr/bin/env python3
"""从 global-metadata.dat 提取字符串字面量。

IL2CPP metadata v31 header:
  0x00 int32 sanity (0xFAB11BAF)
  0x04 int32 version
  0x08 int32 stringLiteralOffset
  0x0c int32 stringLiteralCount
  0x10 int32 stringLiteralDataOffset
  0x14 int32 stringLiteralDataCount
  0x18 int32 stringOffset
  0x1c int32 stringCount

Il2CppStringLiteral (8 bytes):
  int32 length    - UTF-8 字节数
  int32 dataIndex - stringLiteralData 区内的偏移
"""
import struct, sys, os, json

def u32(b, o):
    return struct.unpack_from("<I", b, o)[0]

def i32(b, o):
    return struct.unpack_from("<i", b, o)[0]

def main():
    path = sys.argv[1] if len(sys.argv) > 1 else "global-metadata.dat"
    kw = sys.argv[2] if len(sys.argv) > 2 else ""
    out = sys.argv[3] if len(sys.argv) > 3 else "literals.txt"

    with open(path, "rb") as f:
        buf = f.read()

    sanity = u32(buf, 0)
    version = i32(buf, 4)
    print(f"file={path} size={len(buf)} sanity=0x{sanity:08X} version={version}")
    if sanity != 0xFAB11BAF:
        print("!! sanity 不符，header 偏移可能不同")
        return

    sl_off = i32(buf, 0x08)
    sl_cnt = i32(buf, 0x0c)
    sl_data_off = i32(buf, 0x10)
    sl_data_cnt = i32(buf, 0x14)
    print(f"stringLiteral: offset=0x{sl_off:x} count={sl_cnt}")
    print(f"stringLiteralData: offset=0x{sl_data_off:x} count={sl_data_cnt}")

    # 边界校验
    if not (0 < sl_off < len(buf) and 0 < sl_cnt < 5_000_000):
        print("!! stringLiteral 区间异常")
        return
    if not (0 < sl_data_off < len(buf)):
        print("!! stringLiteralData 区间异常")
        return

    rows = []
    for i in range(sl_cnt):
        p = sl_off + i * 8
        if p + 8 > len(buf):
            break
        length = i32(buf, p)
        data_index = i32(buf, p + 4)
        if length < 0 or length > 100_000:
            continue
        s = sl_data_off + data_index
        if s < 0 or s + length > len(buf):
            continue
        try:
            text = buf[s:s + length].decode("utf-8", errors="replace")
        except Exception:
            continue
        rows.append(text)

    print(f"解析出 {len(rows)} 条字面量")

    if kw:
        hits = [t for t in rows if kw.lower() in t.lower()]
        print(f"含 '{kw}' 的: {len(hits)}")
        for t in hits[:40]:
            flat = t.replace("\n", "\\n")
            print("  ", flat[:220])
    else:
        with open(out, "w", encoding="utf-8") as f:
            for t in rows:
                f.write(t.replace("\n", "\\n") + "\n")
        print(f"已写入 {out}")

if __name__ == "__main__":
    main()
