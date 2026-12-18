#!/usr/bin/env bash
# Fetches the bundled fonts (pinned in fonts.lock), checks their SHA-256 and extracts only the
# files Klex embeds, plus their licences into windows/licenses/. Then gen-icons.py subsets the
# Lucide icon font to the glyphs listed there and writes src/ui/icons.rs.
#   ./fetch-fonts.sh          (needs curl, unzip, tar, and python with fonttools for the subset)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
lic="$here/../../../licenses"
tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
fetch() { # name -> file
  local line url sum
  line="$(grep -E "^$1 " "$here/fonts.lock")"; url="$(awk '{print $2}' <<<"$line")"; sum="$(awk '{print $3}' <<<"$line")"
  curl -fsSL -o "$tmp/$1" "$url"
  echo "$sum  $tmp/$1" | sha256sum -c --quiet - || { echo "fetch-fonts: $1 checksum mismatch" >&2; exit 1; }
}
fetch inter; fetch jbmono; fetch lucide
unzip -q -j -o "$tmp/inter" 'extras/ttf/Inter-Regular.ttf' 'extras/ttf/Inter-SemiBold.ttf' \
  'extras/ttf/Inter-Bold.ttf' 'extras/ttf/Inter-Black.ttf' -d "$here"
unzip -q -p "$tmp/inter" LICENSE.txt > "$lic/Inter-OFL.txt"
unzip -q -j -o "$tmp/jbmono" 'fonts/ttf/JetBrainsMono-Regular.ttf' 'fonts/ttf/JetBrainsMono-Bold.ttf' -d "$here"
unzip -q -p "$tmp/jbmono" OFL.txt > "$lic/JetBrainsMono-OFL.txt"
tar xzf "$tmp/lucide" -C "$tmp" package/font/lucide.ttf package/font/codepoints.json package/LICENSE
cp "$tmp/package/LICENSE" "$lic/Lucide-ISC.txt"
"${PYTHON:-python3}" "$here/gen-icons.py" "$tmp/package/font/lucide.ttf" "$tmp/package/font/codepoints.json"
ls -la "$here"/*.ttf
