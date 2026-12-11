#!/usr/bin/env python3
"""Demux CriWare .usm: pull @SFV (video) / @SFA (audio) payloads out of the chunk stream.

USM layout:
  0x00 "CRID" + block size(4 BE) + version(2) + ... ; chunks follow, each:
  4-byte signature ("@SFV" "@SFA" "@ALP" "@CUE" "@UTF" "@AIN" ...) + 4-byte same-size(BE) + payload
"""
import struct, sys, os

SIGS = (b"@SFV", b"@SFA", b"@ALP", b"@CUE", b"@UTF", b"@AIN", b"@AHX", b"@CTR", b"@SBT", b"@SHDR", b"@MHDR")


def demux(path):
    data = open(path, "rb").read()
    if data[:4] != b"CRID":
        raise SystemExit(f"{path}: not a USM (magic {data[:4]!r})")
    video, audio = [], []
    i = 0
    n = len(data)
    chunks = {}
    while i + 8 <= n:
        sig = data[i:i+4]
        if sig in SIGS:
            size = struct.unpack(">I", data[i+4:i+8])[0]
            if size < 8 or i + size > n:
                i += 1
                continue
            payload = data[i+8:i+size]
            chunks[sig] = chunks.get(sig, 0) + 1
            if sig == b"@SFV":
                video.append(payload)
            elif sig == b"@SFA":
                audio.append(payload)
            i += size
        else:
            i += 1
    return video, audio, chunks


def main():
    src = sys.argv[1]
    outdir = sys.argv[2] if len(sys.argv) > 2 else "."
    os.makedirs(outdir, exist_ok=True)
    v, a, chunks = demux(src)
    base = os.path.splitext(os.path.basename(src))[0]
    print(f"{os.path.basename(src)}: chunks={ {k.decode(): v for k, v in chunks.items()} }")
    if v:
        # 每个 @SFV 前 8 字节通常是长度/标志，先按 8 字节跳过试试；失败再退回 0
        for skip in (8, 0, 16, 4):
            blob = b"".join(p[skip:] for p in v)
            p = os.path.join(outdir, base + f".v{skip}.h264")
            open(p, "wb").write(blob)
            print(f"  video -> {p} ({len(blob)} bytes, skip={skip})")
    if a:
        blob = b"".join(a)
        p = os.path.join(outdir, base + ".adx")
        open(p, "wb").write(blob)
        print(f"  audio -> {p} ({len(blob)} bytes)")


if __name__ == "__main__":
    main()
