#!/usr/bin/env bash
# Everything that must pass before a commit: fmt, clippy (Linux and Windows targets, warnings are
# errors) and the core tests. Exits non-zero on the first failure.
set -euo pipefail
cd "$(dirname "$0")"
cargo fmt --check
for t in x86_64-unknown-linux-gnu x86_64-pc-windows-gnu; do
  cargo clippy -q --workspace --all-targets --target "$t" -- -D warnings
done
cargo test -q -p klex-core
cargo test -q -p klex-desktop --lib
echo "check.sh: all clean"
