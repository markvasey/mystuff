#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_EXEC="$SCRIPT_DIR/run.sh"
ICON_PATH="$SCRIPT_DIR/assets/icon.svg"
DESKTOP_FILE_NAME="MyNotes.desktop"

DESKTOP_CONTENT="[Desktop Entry]
Type=Application
Version=1.0
Name=MyNotes
GenericName=Personal Notes Manager
Comment=Secure local Rust notes manager with Evernote ENEX import and Dropbox HTML sync
Exec=$APP_EXEC
Path=$SCRIPT_DIR
Icon=$ICON_PATH
Terminal=false
Categories=Office;Utility;
Keywords=notes;evernote;enex;markdown;notebooks;
StartupNotify=true
StartupWMClass=MyNotes
"

# 1. Install into Application Launcher (~/.local/share/applications)
APP_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$APP_DIR"
APP_DESKTOP="$APP_DIR/$DESKTOP_FILE_NAME"
printf '%s' "$DESKTOP_CONTENT" > "$APP_DESKTOP"
chmod +x "$APP_DESKTOP"
echo "Installed launcher: $APP_DESKTOP"

if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$APP_DIR" 2>/dev/null || true
fi

# 2. Install onto Desktop (~/Desktop) if present
if [[ -d "$HOME/Desktop" ]]; then
    DESK_FILE="$HOME/Desktop/$DESKTOP_FILE_NAME"
    printf '%s' "$DESKTOP_CONTENT" > "$DESK_FILE"
    chmod +x "$DESK_FILE"
    if command -v gio >/dev/null 2>&1; then
        gio set "$DESK_FILE" metadata::trusted true 2>/dev/null || true
    fi
    echo "Installed desktop shortcut: $DESK_FILE"
fi
