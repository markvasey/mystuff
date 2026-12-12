#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export PATH="$HOME/.cargo/bin:$PATH"

cd "$SCRIPT_DIR"

if [[ "${1:-}" == "--release" ]] || [[ ! -x "$SCRIPT_DIR/target/release/1password-viewer" ]]; then
    echo "Building 1PasswordViewer (release)..."
    cargo build --release
fi

exec "$SCRIPT_DIR/target/release/1password-viewer"
