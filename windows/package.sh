#!/usr/bin/env bash
# Release packages for Windows x64 into out/:
#   Klex-<version>-windows-x64.zip  (klex.exe, libmpv-2.dll, klex.ico, licenses/) — portable
#   Klex-<version>-setup.exe        (NSIS per-user installer; the in-app updater runs it with /S)
# libmpv-2.dll must match mpv.lock. makensis: a local one, else the pinned Debian image (the
# project is mounted at the same path in the Docker daemon).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here"
version="$(sed -n 's/^version = "\(.*\)"/\1/p' Cargo.toml | head -1)"
NSIS_IMAGE="debian@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e"

[ "${SKIP_BUILD:-0}" = 1 ] || ./build-windows.sh >/dev/null
. ./mpv.lock
dll=out/windows/libmpv-2.dll
got="$(sha256sum "$dll" | cut -d' ' -f1)"
[ "$got" = "$MPV_DLL_SHA256" ] || { echo "package: $dll doesn't match mpv.lock" >&2; exit 1; }

stage="out/stage"
rm -rf "$stage"; mkdir -p "$stage/licenses"
cp out/windows/klex.exe "$dll" assets/klex.ico "$stage/"
cp ../LICENSE "$stage/licenses/Klex-LICENSE.txt"
# Bundled fonts and icons (embedded in klex.exe): Inter, JetBrains Mono (SIL OFL 1.1), Lucide (ISC).
cp licenses/*.txt "$stage/licenses/"
cat > "$stage/licenses/mpv-and-ffmpeg.txt" <<TXT
Klex for Windows plays video with libmpv ($MPV_VERSION, client API $MPV_CLIENT_API), the
shinchiro/mpv-winbuild-cmake build $MPV_FILE (sha256 $MPV_SHA256), loaded at run time.
mpv: https://mpv.io (GPL-2.0-or-later as built; https://github.com/mpv-player/mpv)
FFmpeg and the other libraries inside libmpv-2.dll are under their own licenses (LGPL/GPL and
others); sources: https://github.com/shinchiro/mpv-winbuild-cmake (release $MPV_RELEASE).
TXT
{
  echo "Rust crates built into klex.exe (name version: license):"
  cargo tree -q -p klex-desktop --target x86_64-pc-windows-gnu -e normal --prefix none --format '{p}: {l}' 2>/dev/null \
    | sed 's/ (.*)//' | sort -u
} > "$stage/licenses/rust-crates.txt"

zip="out/Klex-$version-windows-x64.zip"
rm -f "$zip"
(cd "$stage" && zip -q -r -X "../$(basename "$zip")" .)
setup="out/Klex-$version-setup.exe"
nsi="$here/installer/klex.nsi"
if command -v makensis >/dev/null; then
  makensis -V2 -DVERSION="$version" -DSRC="$here/$stage" -DOUT="$here/$setup" "$nsi"
else
  docker run --rm -v "$here:$here" -w "$here" "$NSIS_IMAGE" sh -c \
    "apt-get update -qq >/dev/null && apt-get install -y -qq nsis >/dev/null && makensis -V2 -DVERSION=$version -DSRC=$here/$stage -DOUT=$here/$setup $nsi && chown $(id -u):$(id -g) $here/$setup"
fi
ls -la "$zip" "$setup"
sha256sum "$zip" "$setup"
