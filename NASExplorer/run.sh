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

# If an older nasexplorer background process is still running from a previous build (different inode), stop it so the new binary serves the updated UI.
if command -v pgrep >/dev/null 2>&1; then
  CUR_INODE="$(stat -c '%i' "$BIN" 2>/dev/null || true)"
  for pid in $(pgrep -x nasexplorer 2>/dev/null || true); do
    PROC_INODE="$(stat -L -c '%i' "/proc/$pid/exe" 2>/dev/null || true)"
    if [[ -n "$CUR_INODE" && "$PROC_INODE" != "$CUR_INODE" ]]; then
      echo "Stopping outdated NAS Explorer background instance (PID $pid)..."
      kill "$pid" 2>/dev/null || true
      for _ in 1 2 3 4 5 6 7 8 9 10; do
        kill -0 "$pid" 2>/dev/null || break
        sleep 0.1
      done
    fi
  done
fi

exec "$BIN" "$@"
