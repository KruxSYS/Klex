#!/usr/bin/env bash
# DOCS ONLY: makes media/preview.bif (Plex preview thumbnails, BIF) from media/clip.mp4: a 240 px
# frame every 10 s. mockplex.py serves it for /library/parts/*/indexes/sd when it exists.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
ffmpeg -v error -i "$here/media/clip.mp4" -vf "fps=1/10,scale=240:-2" -q:v 6 "$tmp/f%05d.jpg"
python3 -I - "$tmp" "$here/media/preview.bif" <<'PY'
import os, struct, sys
src, out = sys.argv[1], sys.argv[2]
frames = sorted(f for f in os.listdir(src) if f.endswith(".jpg"))
data = [open(os.path.join(src, f), "rb").read() for f in frames]
head = bytes([0x89, 0x42, 0x49, 0x46, 0x0D, 0x0A, 0x1A, 0x0A]) + struct.pack("<III", 0, len(data), 10000)
head += b"\0" * (64 - len(head))
off = 64 + (len(data) + 1) * 8
index = b""
for i, d in enumerate(data):
    index += struct.pack("<II", i, off)
    off += len(d)
index += struct.pack("<II", 0xFFFFFFFF, off)
with open(out, "wb") as f:
    f.write(head + index + b"".join(data))
print(f"{out}: {len(data)} frames")
PY
