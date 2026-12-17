#!/bin/sh
# Makes the update signing key once (ed25519, ~/keys/klex-windows-update.key, mode 600) and writes
# only its PUBLIC half into klex-core/src/update/pubkey.bin. Never prints or copies the private key.
set -eu
KEY="${KLEX_UPDATE_KEY:-$HOME/keys/klex-windows-update.key}"
PUB="$(dirname "$0")/klex-core/src/update/pubkey.bin"
mkdir -p "$(dirname "$KEY")"
if [ ! -f "$KEY" ]; then
  (umask 077; openssl genpkey -algorithm ed25519 -out "$KEY")
  echo "made $KEY"
fi
openssl pkey -in "$KEY" -pubout -outform DER | tail -c 32 > "$PUB"
echo "public key -> $PUB ($(wc -c < "$PUB") bytes)"
