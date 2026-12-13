#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"

cd "$SCRIPT_DIR"

if [[ "${1:-}" == "--release" ]]; then
    shift
    echo "Building MyNotes (release)..."
    cargo build --release
elif [[ ! -x "$SCRIPT_DIR/target/release/mynotes" ]]; then
    echo "Building MyNotes (release)..."
    cargo build --release
fi

exec "$SCRIPT_DIR/target/release/mynotes" "$@"
