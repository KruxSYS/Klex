#!/bin/bash
# DOCS ONLY: the "video" for readme-shots.mjs. Each still in art/ becomes a 2 h 10 min HLS stream
# (6 fps, a keyframe every 2 s, 6 s segments; silent stereo AAC), so a room or a channel can be
# joined at any position. About 1.5 GB in all: keep it outside the repository.
#   service/test/readme-shots/make-hls.sh /some/dir
set -euo pipefail
OUT=${1:?usage: make-hls.sh <output dir>}
ART="$(cd "$(dirname "$0")" && pwd)/art"
for n in northern-lights starling-bay; do
  mkdir -p "$OUT/$n"
  ffmpeg -loglevel error -y -loop 1 -framerate 6 -i "$ART/still-$n.jpg" -f lavfi -i anullsrc=r=44100:cl=stereo -t 7800 \
    -vf "scale=1280:720,format=yuv420p" -c:v libx264 -preset veryfast -tune stillimage -profile:v main \
    -g 12 -keyint_min 12 -sc_threshold 0 -c:a aac -b:a 32k \
    -f hls -hls_time 6 -hls_playlist_type vod -hls_segment_filename "$OUT/$n/seg%04d.ts" "$OUT/$n/index.m3u8" &
done
wait
