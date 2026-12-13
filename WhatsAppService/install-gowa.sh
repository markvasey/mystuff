#!/bin/bash
set -euo pipefail

# Installs the latest standalone Linux GOWA (go-whatsapp-web-multidevice / whatsmeow) binary
# into $HOME/.whatsapp_service/gowa (outside Dropbox to avoid SQLite file-locking issues).

INSTALL_DIR="${GOWA_HOME:-$HOME/.whatsapp_service/gowa}"
mkdir -p "$INSTALL_DIR"

ARCH="$(uname -m)"
case "$ARCH" in
    x86_64|amd64) TARGET_ARCH="amd64" ;;
    aarch64|arm64) TARGET_ARCH="arm64" ;;
    *)
        echo "Unsupported CPU architecture: $ARCH" >&2
        exit 1
        ;;
esac

API_URL="https://api.github.com/repos/aldinokemal/go-whatsapp-web-multidevice/releases/latest"
if [ "${1:-}" != "" ]; then
    API_URL="https://api.github.com/repos/aldinokemal/go-whatsapp-web-multidevice/releases/tags/$1"
fi

echo "[install-gowa] Fetching release metadata from $API_URL ..."
RELEASE_JSON="$(curl -fsSL "$API_URL")"

ASSET_URL="$(printf '%s' "$RELEASE_JSON" | grep -Eo 'https://github.com/aldinokemal/go-whatsapp-web-multidevice/releases/download/[^"]+' | grep -i "linux" | grep -i "$TARGET_ARCH" | head -n 1 || true)"

if [ -z "$ASSET_URL" ]; then
    echo "Could not find a linux/$TARGET_ARCH asset in the release." >&2
    echo "Available download URLs:" >&2
    printf '%s' "$RELEASE_JSON" | grep -Eo 'https://github.com/aldinokemal/go-whatsapp-web-multidevice/releases/download/[^"]+' >&2 || true
    exit 1
fi

FILENAME="$(basename "$ASSET_URL")"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "[install-gowa] Downloading $ASSET_URL ..."
curl -fL "$ASSET_URL" -o "$TMP_DIR/$FILENAME"

BIN_OUT="$INSTALL_DIR/gowa"
case "$FILENAME" in
    *.zip)
        unzip -qo "$TMP_DIR/$FILENAME" -d "$TMP_DIR/extracted"
        FOUND_BIN="$(find "$TMP_DIR/extracted" -type f -perm /111 -o -name '*linux*' -o -name 'whatsapp*' -o -name 'gowa*' | head -n 1)"
        if [ -z "$FOUND_BIN" ]; then
            FOUND_BIN="$(find "$TMP_DIR/extracted" -type f | head -n 1)"
        fi
        cp "$FOUND_BIN" "$BIN_OUT"
        ;;
    *.tar.gz|*.tgz)
        tar -xzf "$TMP_DIR/$FILENAME" -C "$TMP_DIR"
        FOUND_BIN="$(find "$TMP_DIR" -maxdepth 2 -type f ! -name "$FILENAME" | head -n 1)"
        cp "$FOUND_BIN" "$BIN_OUT"
        ;;
    *)
        cp "$TMP_DIR/$FILENAME" "$BIN_OUT"
        ;;
esac

chmod +x "$BIN_OUT"
echo "[install-gowa] Installed GOWA binary to: $BIN_OUT"
echo "[install-gowa] Next step: run ./start-gowa.sh"
