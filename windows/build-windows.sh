#!/usr/bin/env bash
# Builds klex.exe (and the mpv-smoke helper) for Windows x64 with mingw-w64 and puts them in
# out/windows/ beside the pinned libmpv-2.dll (./fetch-mpv.sh first).
#
#   ./build-windows.sh            release build
#   ./build-windows.sh --debug
set -euo pipefail
shopt -s inherit_errexit 2>/dev/null || true
here="$(cd "$(dirname "$0")" && pwd)"
cd "$here"
profile=release; flag=--release
[ "${1:-}" = --debug ] && { profile=debug; flag=; }
target=x86_64-pc-windows-gnu
cargo build $flag --target "$target" -p klex-desktop --bins
out="$here/out/windows"
mkdir -p "$out"
cp "target/$target/$profile/klex.exe" "target/$target/$profile/mpv-smoke.exe" "$out/"
if [ -f third_party/mpv/libmpv-2.dll ]; then
  cp third_party/mpv/libmpv-2.dll "$out/"
else
  echo "build-windows: no third_party/mpv/libmpv-2.dll (run ./fetch-mpv.sh)" >&2
fi
# Only Windows system DLLs may be imported: the C runtime is linked statically and libmpv is
# loaded at run time, so it must not appear here.
allowed='^(kernel32|user32|gdi32|opengl32|ntdll|advapi32|shell32|ole32|oleaut32|comctl32|comdlg32|uxtheme|dwmapi|imm32|winmm|ws2_32|userenv|bcrypt|bcryptprimitives|crypt32|secur32|ncrypt|ntdll|shlwapi|version|setupapi|hid|dbghelp|propsys|cfgmgr32|powrprof|iphlpapi|dnsapi|winhttp|msvcrt|ucrtbase|api-ms-win-[a-z0-9-]+|synchronization|credui|windows\.ui|combase|d3d11|dxgi|winspool\.drv)\.dll$'
bad=0
for exe in "$out/klex.exe" "$out/mpv-smoke.exe"; do
  while read -r dll; do
    if ! echo "$dll" | tr 'A-Z' 'a-z' | grep -Eq "$allowed"; then
      echo "build-windows: $(basename "$exe") imports $dll" >&2; bad=1
    fi
  done < <(x86_64-w64-mingw32-objdump -p "$exe" | sed -n 's/^\s*DLL Name: //p')
done
[ "$bad" = 0 ] || exit 1
ls -la "$out"
