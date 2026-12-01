#!/bin/bash
# TEST / DOCS ONLY: build the "shots" APK for the screenshot rig, a debug build that
#   * installs as com.kruxsys.klex.shots (-PklexIdSuffix), beside a signed release, which keeps its sign-in;
#   * trusts the local mitmproxy CA (a temporary debug-only overlay, removed again; never committed);
#   * starts with the mock sync server, ws://sync.example.com (answered by the rig's proxy).
# Also copies the CA where compose.shots.yaml mounts it.   Output: tools/screenshots/out/klex-shots.apk
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$(cd "$HERE/../.." && pwd)"
CA_DIR="${MITM_CA_DIR:-$HOME/.mitmproxy}"
[ -f "$CA_DIR/mitmproxy-ca-cert.pem" ] || { echo "No mitmproxy CA in $CA_DIR (run mitmdump once to create it)" >&2; exit 1; }
mkdir -p "$HERE/.ca" "$HERE/out"
cp "$CA_DIR"/mitmproxy-ca.pem "$CA_DIR"/mitmproxy-ca-cert.pem "$HERE/.ca/"
DBG="$SRC/app/src/debug/res"
[ -e "$DBG" ] && { echo "$DBG exists already; refusing to overwrite it" >&2; exit 1; }
cleanup() { rm -rf "$SRC/app/src/debug"; }
trap cleanup EXIT
mkdir -p "$DBG/raw" "$DBG/xml"
cp "$CA_DIR/mitmproxy-ca-cert.pem" "$DBG/raw/shots_test_ca.pem"
cat > "$DBG/xml/network_security_config.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<!-- TEMPORARY, NOT COMMITTED: the screenshot rig (tools/screenshots) trusts the local mitmproxy CA. -->
<network-security-config xmlns:tools="http://schemas.android.com/tools">
    <base-config cleartextTrafficPermitted="true" tools:ignore="InsecureBaseConfiguration">
        <trust-anchors>
            <certificates src="system" />
            <certificates src="@raw/shots_test_ca" />
        </trust-anchors>
    </base-config>
</network-security-config>
XML
cd "$SRC"
bash ./gradlew -q assembleDebug -PklexIdSuffix=.shots -PKRUXSYS_SYNC_URL=ws://sync.example.com
cp app/build/outputs/apk/debug/app-debug.apk "$HERE/out/klex-shots.apk"
echo "$HERE/out/klex-shots.apk"
