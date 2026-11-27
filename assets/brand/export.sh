#!/usr/bin/env bash
# Regenerates the app's bitmap brand assets from the SVGs in this folder (needs inkscape).
# The adaptive icon's layers are vector drawables (res/drawable/ic_launcher_*.xml), drawn from the
# same K mark paths, so only the legacy launcher PNGs and the TV banner are bitmaps.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
res="$here/../../app/src/main/res"
png() { inkscape "$1" --export-type=png --export-filename="$2" -w "$3" -h "$4" >/dev/null 2>&1; }
for d in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
  dir="${d%%:*}"; px="${d##*:}"
  png "$here/klex-icon.svg" "$res/mipmap-$dir/ic_launcher.png" "$px" "$px"
  png "$here/klex-icon-round.svg" "$res/mipmap-$dir/ic_launcher_round.png" "$px" "$px"
done
png "$here/klex-banner.svg" "$res/drawable-xhdpi/tv_banner.png" 320 180
png "$here/klex-icon.svg" "$here/../../app/src/main/ic_launcher-playstore.png" 512 512
png "$here/klex-banner.svg" "$here/klex-banner-1280.png" 1280 720
command -v optipng >/dev/null && optipng -quiet -o5 "$res"/mipmap-*/ic_launcher*.png "$res/drawable-xhdpi/tv_banner.png" || true
# README picture (a launcher mock-up around the banner), 2x for sharp display at 960 px.
png "$here/readme-launcher.svg" "$here/../../docs/screenshots/launcher-tile.png" 1920 880
command -v optipng >/dev/null && optipng -quiet -o5 "$here/../../docs/screenshots/launcher-tile.png" || true
