#!/usr/bin/env bash
# Publishes a release APK to the Klex download page.
#
#   service/web/publish-apk.sh app/build/outputs/apk/release/app-release.apk [--notes "<text>" | --notes-file <path>]
#
# The optional release notes (plain text, cut to 500 characters) go into latest.json as "notes"; the in-app
# updater (2.6.0+) shows them in its offer. Without them latest.json has no "notes" field, as before.
#
# Writes it to service/web/release/ as klex-<version>.apk, with latest.json and the _meta.html fragment
# that /download includes, removes any older klex-*.apk there, and copies the APK to dist/.
#
# release/ is tracked in git and baked into the web image (service/web/Dockerfile, which also adds
# klex-latest.apk as a link to the current file): a deploy is a git export, so only a committed APK
# reaches the site. Then: commit service/web/release/ and deploy (or restage). Only the current
# version is kept in the tree, so the repository grows by one APK per release.
set -euo pipefail

usage="usage: publish-apk.sh <release.apk> [--notes <text> | --notes-file <path>]"
apk=""
notes=""
have_notes=0
while [ $# -gt 0 ]; do
  case "$1" in
    --notes) [ $# -ge 2 ] || { echo "$usage" >&2; exit 2; }; notes="$2"; have_notes=1; shift 2 ;;
    --notes=*) notes="${1#--notes=}"; have_notes=1; shift ;;
    --notes-file) [ $# -ge 2 ] && [ -f "$2" ] || { echo "--notes-file needs a readable file" >&2; exit 2; }
      notes="$(cat "$2")"; have_notes=1; shift 2 ;;
    -h|--help) echo "$usage"; exit 0 ;;
    -*) echo "unknown option: $1" >&2; echo "$usage" >&2; exit 2 ;;
    *) [ -z "$apk" ] || { echo "$usage" >&2; exit 2; }; apk="$1"; shift ;;
  esac
done
[ -n "$apk" ] || { echo "$usage" >&2; exit 2; }
[ -f "$apk" ] || { echo "no such file: $apk" >&2; exit 1; }

# Release notes as a JSON string body: CR dropped, other control characters (but newline and tab) removed,
# trimmed, cut to 500 characters (not bytes), then \ " newline and tab escaped.
notes_json=""
if [ "$have_notes" = 1 ]; then
  notes="$(LC_ALL=C.UTF-8 printf '%s' "$notes" | LC_ALL=C.UTF-8 tr -d '\000-\010\013-\037\177')"
  notes="${notes#"${notes%%[![:space:]]*}"}"
  notes="${notes%"${notes##*[![:space:]]}"}"
  notes="$(LC_ALL=C.UTF-8 bash -c 'n="$1"; printf "%s" "${n:0:500}"' _ "$notes")"
  if [ -n "$notes" ]; then
    esc="${notes//\\/\\\\}"
    esc="${esc//\"/\\\"}"
    esc="${esc//$'\t'/\\t}"
    esc="${esc//$'\n'/\\n}"
    notes_json=$',\n  "notes": "'"$esc"'"'
  fi
fi

here="$(cd "$(dirname "$0")" && pwd)"
repo="$(cd "$here/../.." && pwd)"
out="$here/release"
mkdir -p "$out" "$repo/dist"

# aapt2 from the newest Android build-tools.
aapt2="$(ls -d "${ANDROID_HOME:?set ANDROID_HOME}"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -1)"
[ -x "$aapt2" ] || { echo "aapt2 not found under \$ANDROID_HOME/build-tools" >&2; exit 1; }
apksigner="$(dirname "$aapt2")/apksigner"

badging="$("$aapt2" dump badging "$apk")"
version="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<<"$badging" | head -1)"
code="$(sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" <<<"$badging" | head -1)"
minsdk="$(sed -n "s/^minSdkVersion:'\([0-9]*\)'.*/\1/p" <<<"$badging" | head -1)"
label="$(sed -n "s/^application-label:'\([^']*\)'.*/\1/p" <<<"$badging" | head -1)"
[ -n "$version" ] && [ -n "$code" ] && [ -n "$minsdk" ] || { echo "could not read the APK's version" >&2; exit 1; }

# Refuse an unsigned or debug-signed APK: the site only offers the release key's builds.
if [ -x "$apksigner" ]; then
  certs="$("$apksigner" verify --print-certs "$apk" 2>&1)" || { echo "APK signature does not verify" >&2; exit 1; }
  if grep -q "CN=Android Debug" <<<"$certs"; then echo "refusing a debug-signed APK" >&2; exit 1; fi
fi

case "$minsdk" in
  28) android="Android 9" ;; 29) android="Android 10" ;; 30) android="Android 11" ;;
  31) android="Android 12" ;; 32) android="Android 12L" ;; 33) android="Android 13" ;;
  34) android="Android 14" ;; 35) android="Android 15" ;; 36) android="Android 16" ;;
  *) android="API $minsdk" ;;
esac

name="klex-$version.apk"
tmp="$out/.publish-$$"
cp "$apk" "$tmp"
sha="$(sha256sum "$tmp" | cut -d' ' -f1)"
size="$(stat -c %s "$tmp")"
mb="$(awk -v b="$size" 'BEGIN { printf "%.1f", b / 1048576 }')"
when="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
mv -f "$tmp" "$out/$name"
# Only the current version stays (and no copy as klex-latest.apk: the image links that name).
find "$out" -maxdepth 1 -name 'klex-*.apk' ! -name "$name" -delete

cat >"$out/.latest-$$.json" <<JSON
{
  "name": "Klex for Android TV",
  "label": "$label",
  "version": "$version",
  "versionCode": $code,
  "file": "$name",
  "url": "/downloads/$name",
  "latestUrl": "/downloads/klex-latest.apk",
  "sizeBytes": $size,
  "sha256": "$sha",
  "minSdk": $minsdk,
  "minAndroid": "$android",
  "publishedAt": "$when"${notes_json}
}
JSON
mv -f "$out/.latest-$$.json" "$out/latest.json"

cat >"$out/.meta-$$.html" <<HTML
          <a class="btn primary big" href="/downloads/$name" download><svg class="dl-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3v12"/><path d="m7 10 5 5 5-5"/><path d="M4 17v3h16v-3"/></svg><span><span class="dl-main">Download for Android TV</span><span class="sub">$name · $mb MB</span></span></a>
          <p class="version">Version <strong>$version</strong> (build $code) · $android or later · published ${when%%T*}</p>
          <details class="checksums" open>
            <summary>File details</summary>
            <dl class="sums">
              <dt>File</dt><dd><code>$name</code> (also <a href="/downloads/klex-latest.apk">klex-latest.apk</a>)</dd>
              <dt>Size</dt><dd>$size bytes</dd>
              <dt>SHA-256</dt><dd><code>$sha</code></dd>
              <dt>Requires</dt><dd>$android (API $minsdk) or later</dd>
            </dl>
          </details>
HTML
mv -f "$out/.meta-$$.html" "$out/_meta.html"

cp -f "$out/$name" "$repo/dist/$name"
echo "published $name ($size bytes, sha256 $sha, $android+) to $out"
echo "next: git add service/web/release && git commit, then deploy"
