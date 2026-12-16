#!/usr/bin/env bash
# Renders the K app icon (assets/brand/klex-icon.svg) to the PNG the window uses (and, in M6, the
# .exe resource). Run from anywhere; needs inkscape.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
inkscape "$here/../../../assets/brand/klex-icon.svg" --export-type=png --export-width=256 --export-filename="$here/klex-256.png" >/dev/null 2>&1
echo "$here/klex-256.png"
