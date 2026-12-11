#!/usr/bin/env python3
"""Demux CriWare .usm -> Annex-B H.264 that ffmpeg accepts.

Structure learned from the real files:
  chunk        : 4-byte sig + 4-byte BE size (size includes the 8-byte header)
  @SFV payload : u16 headerLen (0x18) + u16 dataFlag + u32 frame# + u32 ? + u32 fps + 8B zero
                 + body
  body (metadata frames): starts with "@UTF" / "#HEADER" / "#METADATA" -> skip
  body (video frame)    : AUD + SPS + PPS + SEI + <slice WITHOUT start code>

The last part is the pitfall: CRI drops the start code in front of the IDR slice,
so ffmpeg treats the whole slice as SEI and reports "SEI type 79 ... truncated".
We re-insert `00 00 00 01 65` right after the first SEI message.
"""
import struct, sys, os

SIGS = (b"@SFV", b"@SFA", b"@ALP", b"@CUE", b"@UTF", b"@MHDR", b"@SHDR")


def is_video_frame(body):
    return body[:4] == b"\x00\x00\x00\x01" and (body[4] & 0x1F) in (1, 5, 7, 9)


def fix_idr(body):
    """Re-insert the IDR slice start code that CRI omitted after the SEI."""
    if b"\x00\x00\x00\x01\x67" not in body:      # only IDR frames carry SPS
        return body
    sei = body.find(b"\x00\x00\x01\x06")
    if sei < 0:
        return body
    p = sei + 4
    if p + 1 >= len(body):
        return body
    psize = body[p + 1]
    p += 2 + psize
    if p >= len(body):
        return body
    return body[:sei] + b"\x00\x00\x00\x01\x65" + body[p:]


def demux(path):
    data = open(path, "rb").read()
    if data[:4] != b"CRID":
        raise SystemExit(f"{path}: not a USM")
    frames, meta, audio = [], 0, 0
    i, n = 0, len(data)
    while i + 8 <= n:
        sig = data[i:i+4]
        if sig in SIGS:
            size = struct.unpack(">I", data[i+4:i+8])[0]
            if 8 <= size <= n - i:
                payload = data[i+8:i+size]
                if sig == b"@SFV" and len(payload) >= 2:
                    hlen = struct.unpack(">H", payload[0:2])[0]
                    body = payload[hlen:] if 0 < hlen < len(payload) else payload
                    if is_video_frame(body):
                        frames.append(fix_idr(body))
                    else:
                        meta += 1
                elif sig in (b"@SFA", b"@ALP"):
                    audio += 1
                i += size
                continue
        i += 1
    return frames, meta, audio


def main():
    src = sys.argv[1]
    out = sys.argv[2] if len(sys.argv) > 2 else os.path.splitext(src)[0] + ".h264"
    frames, meta, audio = demux(src)
    blob = b"".join(frames)
    open(out, "wb").write(blob)
    print(f"{os.path.basename(src)}: video={len(frames)} meta={meta} audio_chunks={audio}")
    print(f"  -> {out} ({len(blob)} bytes)")
    if not frames:
        raise SystemExit("no video frames found")


if __name__ == "__main__":
    main()
