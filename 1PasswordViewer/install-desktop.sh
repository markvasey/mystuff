#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APP_EXEC="$SCRIPT_DIR/run.sh"
ICON_PATH="$SCRIPT_DIR/assets/icon.svg"
DESKTOP_FILE_NAME="1PasswordViewer.desktop"

# Ensure launcher scripts have owner execute permission (0755)
chmod 755 "$APP_EXEC" "${BASH_SOURCE[0]}"

DESKTOP_CONTENT="[Desktop Entry]
Type=Application
Version=1.0
Name=1PasswordViewer
GenericName=Password Vault Viewer
Comment=Lightweight local viewer for 1Password .opvault vaults
Exec=$APP_EXEC
Path=$SCRIPT_DIR
Icon=$ICON_PATH
Terminal=false
Categories=Utility;Security;
Keywords=1password;opvault;vault;password;
StartupNotify=true
StartupWMClass=1PasswordViewer
"

# 1. Install into Application Launcher (~/.local/share/applications)
APP_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$APP_DIR"
APP_DESKTOP="$APP_DIR/$DESKTOP_FILE_NAME"
printf '%s' "$DESKTOP_CONTENT" > "$APP_DESKTOP"
chmod 755 "$APP_DESKTOP"
echo "Installed launcher: $APP_DESKTOP"

if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database "$APP_DIR" 2>/dev/null || true
fi

# 2. Install onto Desktop (~/Desktop) if present
if [[ -d "$HOME/Desktop" ]]; then
    DESK_FILE="$HOME/Desktop/$DESKTOP_FILE_NAME"
    printf '%s' "$DESKTOP_CONTENT" > "$DESK_FILE"
    chmod 755 "$DESK_FILE"
    # Mark trusted on GNOME/Pop!_OS (prefer system /usr/bin/gio so GVFS DBus module is loaded)
    GIO_BIN="/usr/bin/gio"
    if [[ ! -x "$GIO_BIN" ]]; then
        GIO_BIN="$(command -v gio || true)"
    fi
    if [[ -n "$GIO_BIN" ]]; then
        "$GIO_BIN" set "$DESK_FILE" metadata::trusted true 2>/dev/null || true
    fi
    echo "Installed desktop shortcut: $DESK_FILE"
fi
