#!/bin/bash
# TEST / DOCS ONLY: the "video" every title plays in the screenshot rig, made from a generated backdrop (no real
# footage): a slow 60 s pan, looped (stream copy) to 2 h so any resume point exists. ~250 MB, not committed.
#   clip.mp4  what every part plays          big.mp4  4x longer, for a download that is still running in a shot
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:-$HERE/media}"
mkdir -p "$OUT"
SRC="$HERE/art/backdrop-velvet-static.jpg"
ffmpeg -hide_banner -loglevel error -y -loop 1 -framerate 24 -i "$SRC" -f lavfi -i anullsrc=r=48000:cl=stereo \
  -filter_complex "[0:v]scale=3840:2160,zoompan=z='1.0+0.0006*on':x='iw/2-(iw/zoom/2)':y='ih/2-(ih/zoom/2)':d=1440:s=1920x1080:fps=24,format=yuv420p[v]" \
  -map "[v]" -map 1:a -t 60 -c:v libx264 -preset veryfast -crf 30 -g 48 -c:a aac -b:a 64k -movflags +faststart "$OUT/seg.mp4"
ffmpeg -hide_banner -loglevel error -y -stream_loop 119 -i "$OUT/seg.mp4" -c copy -movflags +faststart "$OUT/clip.mp4"
ffmpeg -hide_banner -loglevel error -y -stream_loop 479 -i "$OUT/seg.mp4" -c copy -movflags +faststart "$OUT/big.mp4"
rm -f "$OUT/seg.mp4"
ls -lh "$OUT"
