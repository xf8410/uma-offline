#!/usr/bin/env python3
"""Verify every release volume in one pass: tar -> XOR -> magic detect."""
import io, os, sys, tarfile, urllib.request, collections

BASE = bytes([0x53,0x2B,0x46,0x31,0xE4,0xA7,0xB9,0x47,0x3E,0x7C,0xFB])
REL = "https://github.com/xf8410/uma-offline/releases/download/"

MAGICS = [
    (b"UnityFS", "UnityFS"),
    (b"CRID", "CriUSM"),
    (b"ACB\x00", "ACB"),
    (b"AFS2", "AFS2/AWB"),
    (b"FSB5", "FSB5"),
    (b"OggS", "OGG"),
    (b"RIFF", "RIFF/WAV"),
    (b"ID3\x03", "MP3"),
    (b"PK\x03\x04", "ZIP"),
    (b"\x1f\x8b", "GZIP"),
]


def detect(b):
    for m, n in MAGICS:
        if b.startswith(m):
            return n
    return "?"


def xdec(b):
    o = bytearray(b)
    for i in range(256, len(o)):
        o[i] ^= BASE[i % 11]
    return bytes(o)


def fetch(url, path, timeout=600):
    req = urllib.request.Request(url, headers={"User-Agent": "verify"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        data = r.read()
    open(path, "wb").write(data)
    return len(data)


def check(tag, volname):
    print("=" * 18, tag, "|", volname, "=" * 18, flush=True)
    tmp = "/tmp/" + volname
    try:
        n = fetch(REL + tag + "/" + volname, tmp)
        print("  downloaded %d bytes" % n)
    except Exception as e:
        print("  DOWNLOAD FAIL:", e)
        return None
    try:
        tf = tarfile.open(tmp, "r:")
        ms = [m for m in tf.getmembers() if m.isfile()]
        print("  tar members: %d, total %.2f MiB" % (len(ms), sum(m.size for m in ms) / 1048576))
    except Exception as e:
        print("  TAR FAIL:", e)
        return None
    raw_hist = collections.Counter()
    dec_hist = collections.Counter()
    samples = []
    for m in ms:
        try:
            fh = tf.extractfile(m)
            head = fh.read(512)
        except Exception:
            continue
        r = detect(head)
        d = detect(xdec(head))
        raw_hist[r] += 1
        dec_hist[d] += 1
        if len(samples) < 5:
            samples.append((m.name, m.size, r, d, head[:8].hex()))
    print("  raw magic:", dict(raw_hist))
    print("  xor   magic:", dict(dec_hist))
    for nm, sz, r, d, h in samples:
        print("    %-64s %9d  raw=%-10s dec=%-10s head=%s" % (nm, sz, r, d, h))
    return dec_hist


JOBS = [
    ("android-3dcutt-v1", "_3d_cutt-part0001.tar"),
    ("android-sound-c-v1", "sound-part0001.tar"),
    ("android-sound-b-v1", "sound-part0001.tar"),
    ("android-sound-l1-v1", "sound-part0001.tar"),
    ("android-sound-v1", "sound-part0001.tar"),
    ("android-sound-sj-v1", "sound-part0001.tar"),
    ("android-chara-v1", "chara-part0001.tar"),
    ("android-misc-v1", "misc-part0001.tar"),
    ("android-card-v1", "card-part0001.tar"),
    ("android-movie-v1", "movie-part0001.tar"),
    ("android-ui-v1", "ui-part0001.tar"),
    ("android-prologue-v1", "prologue-part0001.tar"),
]

def main():
    agg = {}
    for tag, vol in JOBS:
        h = check(tag, vol)
        if h is not None:
            agg[tag] = dict(h)
    print()
    print("=" * 22, "SUMMARY", "=" * 22)
    for tag, h in agg.items():
        print("  %-24s %s" % (tag, h))


if __name__ == "__main__":
    main()
