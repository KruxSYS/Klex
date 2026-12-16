#!/usr/bin/env bash
# TEST ONLY: runs Klex (or another workspace binary/test) on Linux against a libmpv that needs no
# root: Ubuntu 24.04's libmpv2 and its dependencies, downloaded in a container and unpacked into
# $KLEX_LINUX_MPV (default: <project>/analysis/linux-mpv/root).
#
#   ./run-linux.sh setup                 # once: apt-get download in ubuntu:24.04 + dpkg -x
#   ./run-linux.sh [cargo run args…]     # e.g. ./run-linux.sh --bin klex
#   ./run-linux.sh exec <cmd…>           # any command with the libraries on LD_LIBRARY_PATH
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
rig="${KLEX_LINUX_MPV:-$(cd "$here/../.." && pwd)/analysis/linux-mpv/root}"
lib="$rig/usr/lib/x86_64-linux-gnu"

if [ "${1:-}" = setup ]; then
  debs="$(dirname "$rig")/debs"
  mkdir -p "$debs" "$rig"
  # The project path is mounted at the same path in the Docker daemon.
  docker run --rm -v "$debs:/out" ubuntu:24.04 bash -c \
    'apt-get update -qq >/dev/null && apt-get install -y -qq --no-install-recommends --download-only libmpv2 >/dev/null && cp /var/cache/apt/archives/*.deb /out/'
  for f in "$debs"/*.deb; do dpkg -x "$f" "$rig"; done
  ls "$lib"/libmpv.so.2
  exit 0
fi

[ -e "$lib/libmpv.so.2" ] || { echo "run-linux: no libmpv in $lib; run ./run-linux.sh setup" >&2; exit 1; }
export LD_LIBRARY_PATH="$lib:$lib/pulseaudio:$lib/blas:$lib/lapack${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
export KLEX_LIBMPV="$lib/libmpv.so.2"
export KLEX_REQUIRE_MPV=1
export DISPLAY="${DISPLAY:-:99}"
if [ "${1:-}" = exec ]; then shift; exec "$@"; fi
cd "$here"
exec cargo run "$@"
