#!/bin/bash
set -euo pipefail

# Starts the local GOWA (whatsmeow) REST server with its SQLite session database stored
# on local disk under $HOME/.whatsapp_service/gowa (outside Dropbox).

GOWA_HOME="${GOWA_HOME:-$HOME/.whatsapp_service/gowa}"
GOWA_BIN="$GOWA_HOME/gowa"
GOWA_HOST="${GOWA_HOST:-127.0.0.1}"
GOWA_PORT="${GOWA_PORT:-3000}"

if [ ! -x "$GOWA_BIN" ]; then
    echo "GOWA binary not found at $GOWA_BIN." >&2
    echo "Install it first with: ./install-gowa.sh" >&2
    exit 1
fi

mkdir -p "$GOWA_HOME/storages"
cd "$GOWA_HOME"

export APP_HOST="$GOWA_HOST"

echo "[start-gowa] Starting GOWA on http://$GOWA_HOST:$GOWA_PORT (data dir: $GOWA_HOME)"
echo "[start-gowa] First time? Open http://localhost:$GOWA_PORT in your browser to scan the QR code."

exec "$GOWA_BIN" rest --port="$GOWA_PORT" "$@"
