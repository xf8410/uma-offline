#!/usr/bin/env python3
"""Demux CriWare .usm -> raw H.264 streams.

Each @SFV / @ALP chunk payload is:  u16 headerLen (usually 0x18) + body.
The body is *not* always a video frame — the first chunks carry metadata
("@UTF", "#HEADER END ...", "@CUE"). Only bodies that start with an H.264
start code (00 00 00 01 / 00 00 01) are real frames and get concatenated.
"""
import struct, sys, os

SIGS = (b"@SFV", b"@SFA", b"@ALP", b"@CUE", b"@UTF", b"@AIN", b"@AHX", b"@CTR", b"@SBT", b"@SHDR", b"@MHDR")


def is_h264(body):
    if len(body) < 4:
        return False
    if body[0:4] == b"\x00\x00\x00\x01":
        return True
    if body[0:3] == b"\x00\x00\x01":
        return True
    return False


def split(payload):
    if len(payload) < 2:
        return b""
    hlen = struct.unpack(">H", payload[0:2])[0]
    if 0 < hlen < len(payload):
        return payload[hlen:]
    return payload


def demux(path):
    data = open(path, "rb").read()
    if data[:4] != b"CRID":
        raise SystemExit(f"{path}: not a USM")
    video, alpha, audio, meta = [], [], [], 0
    i, n = 0, len(data)
    counts = {}
    while i + 8 <= n:
        sig = data[i:i+4]
        if sig in SIGS:
            size = struct.unpack(">I", data[i+4:i+8])[0]
            if size < 8 or i + size > n:
                i += 1
                continue
            counts[sig] = counts.get(sig, 0) + 1
            body = split(data[i+8:i+size])
            if sig in (b"@SFV", b"@ALP"):
                if is_h264(body):
                    (video if sig == b"@SFV" else alpha).append(body)
                else:
                    meta += 1
            elif sig == b"@SFA":
                audio.append(body)
            i += size
        else:
            i += 1
    return video, alpha, audio, counts, meta


def main():
    src = sys.argv[1]
    outdir = sys.argv[2] if len(sys.argv) > 2 else "."
    os.makedirs(outdir, exist_ok=True)
    v, a, s, counts, meta = demux(src)
    base = os.path.splitext(os.path.basename(src))[0]
    print(f"{os.path.basename(src)}: " + ", ".join(f"{k.decode()}x{n}" for k, n in counts.items())
          + f", non-frame bodies={meta}")
    if v:
        p = os.path.join(outdir, base + ".h264")
        open(p, "wb").write(b"".join(v))
        print(f"  video -> {p}: {len(v)} frames, {sum(len(x) for x in v)} B")
    else:
        print("  video: no H.264 frames found")
    if a:
        p = os.path.join(outdir, base + ".alpha.h264")
        open(p, "wb").write(b"".join(a))
        print(f"  alpha -> {p}: {len(a)} frames")
    if s:
        p = os.path.join(outdir, base + ".adx")
        open(p, "wb").write(b"".join(s))
        print(f"  audio -> {p}: {sum(len(x) for x in s)} B")


if __name__ == "__main__":
    main()
