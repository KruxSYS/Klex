#!/bin/sh
# Makes assets/klex.ico (16–256 px) from the brand source assets/brand/klex-icon.svg (inkscape +
# ImageMagick). Run again after the SVG changes; klex.ico is committed.
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
svg="$here/../../assets/brand/klex-icon.svg"
tmp="$(mktemp -d)"
for s in 16 24 32 48 64 128 256; do
  inkscape "$svg" --export-type=png --export-filename="$tmp/$s.png" -w "$s" -h "$s" >/dev/null 2>&1
done
convert "$tmp/16.png" "$tmp/24.png" "$tmp/32.png" "$tmp/48.png" "$tmp/64.png" "$tmp/128.png" "$tmp/256.png" "$here/klex.ico"
cp "$tmp/256.png" "$here/klex-256.png"
rm -rf "$tmp"
echo "made $here/klex.ico"
