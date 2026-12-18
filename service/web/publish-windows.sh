#!/usr/bin/env bash
# Publishes Klex for Windows to the download page and the in-app updater's feed.
#
#   service/web/publish-windows.sh [--notes "<text>" | --notes-file <path>]
#
# Takes windows/out/Klex-<version>-setup.exe and windows/out/Klex-<version>-windows-x64.zip
# (made by windows/package.sh), signs the installer with the update key (ed25519,
# ~/keys/klex-windows-update.key or $KLEX_UPDATE_KEY; never printed) and writes:
#   release/latest-windows.json         the feed (/downloads/latest-windows.json)
#   release/windows/<setup.exe, zip>    only the current version is kept
#   release/windows/Klex-latest-setup.exe, Klex-latest-windows-x64.zip   links to them
#   release/windows/_meta.html          the /download page's Windows fragment
# and copies both files to dist/. Then it checks its own work: size, SHA-256 and the signature
# of the published installer against the public key built into the app
# (windows/klex-core/src/update/pubkey.bin), and fails on any mismatch.
#
# release/ is tracked in git and baked into the web image like the APK: commit it, then deploy.
set -euo pipefail

usage="usage: publish-windows.sh [--notes <text> | --notes-file <path>]"
notes=""
have_notes=0
while [ $# -gt 0 ]; do
  case "$1" in
    --notes) [ $# -ge 2 ] || { echo "$usage" >&2; exit 2; }; notes="$2"; have_notes=1; shift 2 ;;
    --notes=*) notes="${1#--notes=}"; have_notes=1; shift ;;
    --notes-file) [ $# -ge 2 ] && [ -f "$2" ] || { echo "--notes-file needs a readable file" >&2; exit 2; }
      notes="$(cat "$2")"; have_notes=1; shift 2 ;;
    -h|--help) echo "$usage"; exit 0 ;;
    *) echo "$usage" >&2; exit 2 ;;
  esac
done

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
win="$repo/windows"
key="${KLEX_UPDATE_KEY:-$HOME/keys/klex-windows-update.key}"
pubbin="$win/klex-core/src/update/pubkey.bin"
out="$here/release"
wdir="$out/windows"

version="$(sed -n 's/^version = "\(.*\)"/\1/p' "$win/Cargo.toml" | head -1)"
[ -n "$version" ] || { echo "can't read the version from windows/Cargo.toml" >&2; exit 1; }
setup_src="$win/out/Klex-$version-setup.exe"
zip_src="$win/out/Klex-$version-windows-x64.zip"
for f in "$setup_src" "$zip_src"; do [ -f "$f" ] || { echo "missing $f (run windows/package.sh)" >&2; exit 1; }; done
[ -f "$key" ] || { echo "no update key at $key (windows/keys.sh makes one)" >&2; exit 1; }

# Release notes as a JSON string body (as publish-apk.sh): control characters out, trimmed,
# 500 characters, \ " tab and newline escaped.
notes_json=""
if [ "$have_notes" = 1 ]; then
  notes="$(LC_ALL=C.UTF-8 printf '%s' "$notes" | LC_ALL=C.UTF-8 tr -d '\000-\010\013-\037\177')"
  notes="${notes#"${notes%%[![:space:]]*}"}"
  notes="${notes%"${notes##*[![:space:]]}"}"
  notes="$(LC_ALL=C.UTF-8 bash -c 'n="$1"; printf "%s" "${n:0:500}"' _ "$notes")"
  if [ -n "$notes" ]; then
    esc="${notes//\\/\\\\}"; esc="${esc//\"/\\\"}"; esc="${esc//$'\t'/\\t}"; esc="${esc//$'\n'/\\n}"
    notes_json=$',\n  "notes": "'"$esc"'"'
  fi
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
# The raw ed25519 public key as a DER SubjectPublicKeyInfo (fixed 12-byte prefix).
pubder="$work/pub.der"
{ printf '\x30\x2a\x30\x05\x06\x03\x2b\x65\x70\x03\x21\x00'; cat "$pubbin"; } >"$pubder"

# The key must be the one the app trusts, or every update would be refused.
if ! cmp -s <(openssl pkey -in "$key" -pubout -outform DER 2>/dev/null | tail -c 32) "$pubbin"; then
  echo "the update key doesn't match the public key built into the app ($pubbin)" >&2
  exit 1
fi

setup="Klex-$version-setup.exe"
zip="Klex-$version-windows-x64.zip"
mkdir -p "$wdir" "$repo/dist"
cp "$setup_src" "$wdir/.$setup.$$"
cp "$zip_src" "$wdir/.$zip.$$"
mv -f "$wdir/.$setup.$$" "$wdir/$setup"
mv -f "$wdir/.$zip.$$" "$wdir/$zip"
# Only the current version stays.
find "$wdir" -maxdepth 1 -type f \( -name 'Klex-*-setup.exe' -o -name 'Klex-*-windows-x64.zip' \) ! -name "$setup" ! -name "$zip" -delete
ln -sfn "$setup" "$wdir/Klex-latest-setup.exe"
ln -sfn "$zip" "$wdir/Klex-latest-windows-x64.zip"
# Klex 1.0.0 reads its feed at /downloads/windows/latest-windows.json (1.0.1+ at /downloads/latest-windows.json):
# the same file under both names, for good.
ln -sfn ../latest-windows.json "$wdir/latest-windows.json"

size="$(stat -c %s "$wdir/$setup")"
sha="$(sha256sum "$wdir/$setup" | cut -d' ' -f1)"
openssl pkeyutl -sign -inkey "$key" -rawin -in "$wdir/$setup" -out "$work/sig" 2>/dev/null
sig="$(base64 -w0 "$work/sig")"
zsize="$(stat -c %s "$wdir/$zip")"
zsha="$(sha256sum "$wdir/$zip" | cut -d' ' -f1)"
mb="$(awk -v b="$size" 'BEGIN { printf "%.1f", b / 1048576 }')"
zmb="$(awk -v b="$zsize" 'BEGIN { printf "%.1f", b / 1048576 }')"
when="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
min_windows="10.0.17763"

cat >"$out/.latest-windows-$$.json" <<JSON
{
  "name": "Klex for Windows",
  "version": "$version",
  "file": "$setup",
  "url": "/downloads/windows/$setup",
  "latestUrl": "/downloads/windows/Klex-latest-setup.exe",
  "sizeBytes": $size,
  "sha256": "$sha",
  "signature": "$sig",
  "minWindows": "$min_windows",
  "publishedAt": "$when"${notes_json}
}
JSON
mv -f "$out/.latest-windows-$$.json" "$out/latest-windows.json"

cat >"$wdir/.meta-$$.html" <<HTML
          <a class="btn primary big" href="/downloads/windows/$setup" download><svg class="dl-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3v12"/><path d="m7 10 5 5 5-5"/><path d="M4 17v3h16v-3"/></svg><span><span class="dl-main">Download for Windows</span><span class="sub">$setup · $mb MB</span></span></a>
          <p class="version">Version <strong>$version</strong> · Windows 10 (1809) or later, 64-bit · published ${when%%T*} · <a href="/downloads/windows/$zip" download>portable zip</a> ($zmb MB)</p>
          <details class="checksums" open>
            <summary>File details</summary>
            <dl class="sums">
              <dt>Installer</dt><dd><code>$setup</code> (also <a href="/downloads/windows/Klex-latest-setup.exe">Klex-latest-setup.exe</a>)</dd>
              <dt>Size</dt><dd>$size bytes</dd>
              <dt>SHA-256</dt><dd><code>$sha</code></dd>
              <dt>Portable zip</dt><dd><code>$zip</code>, $zsize bytes</dd>
              <dt>Zip SHA-256</dt><dd><code>$zsha</code></dd>
            </dl>
          </details>
HTML
mv -f "$wdir/.meta-$$.html" "$wdir/_meta.html"

# --- check what was written ------------------------------------------------------------------
fail() { echo "publish-windows: CHECK FAILED: $*" >&2; exit 1; }
feed="$out/latest-windows.json"
python3 -I - "$feed" <<'PY' || fail "latest-windows.json fields"
import json, sys
f = json.load(open(sys.argv[1]))
want = ["name", "version", "file", "url", "latestUrl", "sizeBytes", "sha256", "signature", "minWindows", "publishedAt"]
extra = set(f) - set(want) - {"notes"}
missing = [k for k in want if k not in f]
sys.exit(1 if extra or missing else 0)
PY
fsize="$(sed -n 's/.*"sizeBytes": *\([0-9]*\).*/\1/p' "$feed")"
fsha="$(sed -n 's/.*"sha256": *"\([0-9a-f]*\)".*/\1/p' "$feed")"
fsig="$(sed -n 's/.*"signature": *"\([^"]*\)".*/\1/p' "$feed")"
ffile="$(sed -n 's/.*"file": *"\([^"]*\)".*/\1/p' "$feed")"
[ -f "$wdir/$ffile" ] || fail "the feed names $ffile, which isn't there"
[ "$(stat -c %s "$wdir/$ffile")" = "$fsize" ] || fail "size"
[ "$(sha256sum "$wdir/$ffile" | cut -d' ' -f1)" = "$fsha" ] || fail "sha256"
printf '%s' "$fsig" | base64 -d >"$work/fsig" 2>/dev/null || fail "signature isn't base64"
openssl pkeyutl -verify -pubin -inkey "$pubder" -keyform DER -rawin -in "$wdir/$ffile" -sigfile "$work/fsig" >/dev/null 2>&1 \
  || fail "the signature doesn't verify with the app's public key"
[ "$(readlink "$wdir/Klex-latest-setup.exe")" = "$ffile" ] || fail "Klex-latest-setup.exe link"
[ "$(readlink "$wdir/latest-windows.json")" = "../latest-windows.json" ] || fail "windows/latest-windows.json (the feed path Klex 1.0.0 reads)"

cp -f "$wdir/$setup" "$wdir/$zip" "$repo/dist/"
echo "published Klex $version for Windows: $setup ($size bytes, sha256 $sha) and $zip ($zsize bytes)"
echo "checked: size, SHA-256 and the signature against the app's built-in key"
echo "next: git add service/web/release && git commit, then deploy"
