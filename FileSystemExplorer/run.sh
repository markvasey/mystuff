#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

export PATH="$HOME/.local/bin:$HOME/.local/go/bin:$PATH"
BIN="$SCRIPT_DIR/fsexplorer"

if [[ "${1:-}" == "--install-desktop" ]]; then
  mkdir -p "$HOME/.local/share/applications"
  install -m 755 "$SCRIPT_DIR/FileSystemExplorer.desktop" "$HOME/.local/share/applications/FileSystemExplorer.desktop"
  command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$HOME/.local/share/applications" 2>/dev/null || true
  if [[ -d "$HOME/Desktop" ]]; then
    install -m 755 "$SCRIPT_DIR/FileSystemExplorer.desktop" "$HOME/Desktop/FileSystemExplorer.desktop"
    if [[ -z "${DBUS_SESSION_BUS_ADDRESS:-}" && -S "/run/user/$(id -u)/bus" ]]; then
      export DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$(id -u)/bus"
    fi
    command -v gio >/dev/null 2>&1 && gio set -t string "$HOME/Desktop/FileSystemExplorer.desktop" metadata::trusted true 2>/dev/null || true
  fi
  echo "Installed File System Explorer desktop & application launchers."
  exit 0
fi

if [[ ! -x "$BIN" ]] || [[ -n "$(find "$SCRIPT_DIR/cmd" "$SCRIPT_DIR/internal" "$SCRIPT_DIR/go.mod" -newer "$BIN" 2>/dev/null || true)" ]]; then
  echo "Building File System Explorer..."
  go build -trimpath -ldflags="-s -w" -o "$BIN" ./cmd/fsexplorer
fi

exec "$BIN" "$@"
