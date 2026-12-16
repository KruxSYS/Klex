#!/usr/bin/env bash
# Downloads the pinned libmpv build (mpv.lock), checks its SHA-256 and unpacks libmpv-2.dll and
# the licence files into windows/third_party/mpv/ (git-ignored). Run once before packaging.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
# shellcheck source=/dev/null
. "$here/mpv.lock"
out="$here/third_party/mpv"
mkdir -p "$out"
archive="$out/$MPV_FILE"
if [ ! -f "$archive" ]; then
  curl -fL --retry 3 -o "$archive.part" "$MPV_URL"
  mv "$archive.part" "$archive"
fi
got="$(sha256sum "$archive" | cut -d' ' -f1)"
if [ "$got" != "$MPV_SHA256" ]; then
  echo "fetch-mpv: SHA-256 mismatch for $MPV_FILE (got $got)" >&2
  rm -f "$archive"
  exit 1
fi
rm -rf "$out/pkg" && mkdir -p "$out/pkg"
7z x -y -o"$out/pkg" "$archive" >/dev/null
cp "$out/pkg/libmpv-2.dll" "$out/libmpv-2.dll"
echo "libmpv-2.dll ($MPV_RELEASE) -> $out"
