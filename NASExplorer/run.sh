#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

export PATH="$HOME/.local/bin:$HOME/.local/go/bin:$PATH"
BIN="$SCRIPT_DIR/nasexplorer"

if [[ "${1:-}" == "--install-desktop" ]]; then
  mkdir -p "$HOME/.local/share/applications"
  install -m 755 "$SCRIPT_DIR/NASExplorer.desktop" "$HOME/.local/share/applications/NASExplorer.desktop"
  rm -f "$HOME/.local/share/applications/nasexplorer.desktop"
  if [[ -d "$HOME/Desktop" ]]; then
    install -m 755 "$SCRIPT_DIR/NASExplorer.desktop" "$HOME/Desktop/NASExplorer.desktop"
    command -v gio >/dev/null 2>&1 && gio set "$HOME/Desktop/NASExplorer.desktop" metadata::trusted true 2>/dev/null || true
  fi
  echo "Installed NAS Explorer desktop & application launchers."
  exit 0
fi

# Rebuild automatically if binary doesn't exist or source files changed
if [[ ! -x "$BIN" ]] || [[ -n "$(find "$SCRIPT_DIR/cmd" "$SCRIPT_DIR/internal" "$SCRIPT_DIR/go.mod" -newer "$BIN" 2>/dev/null || true)" ]]; then
  echo "Building NAS Explorer..."
  go build -trimpath -ldflags="-s -w" -o "$BIN" ./cmd/nasexplorer
fi

exec "$BIN" "$@"
