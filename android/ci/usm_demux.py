#!/usr/bin/env python3
"""Demux CriWare .usm: pull @SFV (video) / @ALP (alpha) / @SFA (audio) payloads.

Every @SFV / @ALP / @SFA payload starts with a CRI frame header whose first
big-endian u16 is the header length (usually 0x0018 = 24). Skip exactly that:
  00 18 | 00 18 | 00 00 00 01 | 00 00 00 00 | 00 00 00 1e
  hlen    ?      frame#        ?              fps
"""
import struct, sys, os

SIGS = (b"@SFV", b"@SFA", b"@ALP", b"@CUE", b"@UTF", b"@AIN", b"@AHX", b"@CTR", b"@SBT", b"@SHDR", b"@MHDR")


def strip_cri_header(payload):
    if len(payload) < 2:
        return b""
    hlen = struct.unpack(">H", payload[0:2])[0]
    if 0 < hlen < len(payload):
        return payload[hlen:]
    return payload


def demux(path):
    data = open(path, "rb").read()
    if data[:4] != b"CRID":
        raise SystemExit(f"{path}: not a USM (magic {data[:4]!r})")
    video, alpha, audio = [], [], []
    chunks = {}
    i, n = 0, len(data)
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
                video.append(strip_cri_header(payload))
            elif sig == b"@ALP":
                alpha.append(strip_cri_header(payload))
            elif sig == b"@SFA":
                audio.append(strip_cri_header(payload))
            i += size
        else:
            i += 1
    return video, alpha, audio, chunks


def main():
    src = sys.argv[1]
    outdir = sys.argv[2] if len(sys.argv) > 2 else "."
    os.makedirs(outdir, exist_ok=True)
    v, a, s, chunks = demux(src)
    base = os.path.splitext(os.path.basename(src))[0]
    print(f"{os.path.basename(src)}: " + ", ".join(f"{k.decode()}x{n}" for k, n in chunks.items()))
    if v:
        blob = b"".join(v)
        p = os.path.join(outdir, base + ".h264")
        open(p, "wb").write(blob)
        print(f"  video -> {p} ({len(blob)} B, {len(v)} frames)")
    if a:
        blob = b"".join(a)
        p = os.path.join(outdir, base + ".alpha.h264")
        open(p, "wb").write(blob)
        print(f"  alpha -> {p} ({len(blob)} B, {len(a)} frames)")
    if s:
        blob = b"".join(s)
        p = os.path.join(outdir, base + ".adx")
        open(p, "wb").write(blob)
        print(f"  audio -> {p} ({len(blob)} B)")


if __name__ == "__main__":
    main()
