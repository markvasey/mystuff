#!/bin/bash
set -euo pipefail

# Starts the local GOWA (whatsmeow) REST server with its SQLite session database stored
# on local disk under $HOME/.whatsapp_service/gowa (outside Dropbox).
#
# Flags:
#   --stop     Stop an already-running GOWA instance and exit
#   --restart  Stop an already-running GOWA instance, then start a fresh one

GOWA_HOME="${GOWA_HOME:-$HOME/.whatsapp_service/gowa}"
GOWA_BIN="$GOWA_HOME/gowa"
GOWA_HOST="${GOWA_HOST:-127.0.0.1}"
GOWA_PORT="${GOWA_PORT:-3000}"

ACTION="start"
EXTRA_ARGS=()
for arg in "$@"; do
    case "$arg" in
        --stop) ACTION="stop" ;;
        --restart) ACTION="restart" ;;
        *) EXTRA_ARGS+=("$arg") ;;
    esac
done

stop_existing_gowa() {
    local pids
    pids="$(pgrep -f "^$GOWA_BIN([[:space:]]|$)" || true)"
    if [ -z "$pids" ]; then
        echo "[start-gowa] No running GOWA process found."
        return 0
    fi
    echo "[start-gowa] Stopping existing GOWA process(es): $pids ..."
    kill $pids 2>/dev/null || true
    for _ in {1..20}; do
        if ! pgrep -f "^$GOWA_BIN([[:space:]]|$)" >/dev/null 2>&1; then
            echo "[start-gowa] Stopped."
            return 0
        fi
        sleep 0.25
    done
    echo "[start-gowa] Process still alive after 5s; sending SIGKILL..."
    kill -9 $pids 2>/dev/null || true
    sleep 0.5
}

if [ "$ACTION" = "stop" ]; then
    stop_existing_gowa
    exit 0
fi

if [ ! -x "$GOWA_BIN" ]; then
    echo "GOWA binary not found at $GOWA_BIN." >&2
    echo "Install it first with: ./install-gowa.sh" >&2
    exit 1
fi

if [ "$ACTION" = "restart" ]; then
    stop_existing_gowa
fi

# Check whether something is already listening on GOWA_PORT BEFORE GOWA opens SQLite
LISTENER_INFO="$(lsof -nP -iTCP:"$GOWA_PORT" -sTCP:LISTEN 2>/dev/null | tail -n +2 || true)"
if [ -n "$LISTENER_INFO" ]; then
    EXISTING_GOWA_PID="$(pgrep -f "^$GOWA_BIN([[:space:]]|$)" | head -n 1 || true)"
    if [ -n "$EXISTING_GOWA_PID" ] && printf '%s\n' "$LISTENER_INFO" | awk '{print $2}' | grep -qx "$EXISTING_GOWA_PID"; then
        echo "[start-gowa] GOWA is already running on http://$GOWA_HOST:$GOWA_PORT (PID $EXISTING_GOWA_PID)."
        echo "[start-gowa] Nothing to start — just run ./run.sh (or use './start-gowa.sh --restart' to restart it)."
        exit 0
    fi

    echo "[start-gowa] ERROR: Port $GOWA_PORT is already in use by another process:" >&2
    echo "COMMAND   PID USER   FD   TYPE DEVICE SIZE/OFF NODE NAME" >&2
    echo "$LISTENER_INFO" >&2
    echo "" >&2
    echo "Either stop that process, or run on another port, e.g.:" >&2
    echo "  GOWA_PORT=3080 ./start-gowa.sh   (and GOWA_URL=http://127.0.0.1:3080 ./run.sh)" >&2
    exit 1
fi

mkdir -p "$GOWA_HOME/storages"
cd "$GOWA_HOME"

export APP_HOST="$GOWA_HOST"

echo "[start-gowa] Starting GOWA on http://$GOWA_HOST:$GOWA_PORT (data dir: $GOWA_HOME)"
echo "[start-gowa] First time? Open http://localhost:$GOWA_PORT in your browser to scan the QR code."

exec "$GOWA_BIN" rest --port="$GOWA_PORT" "${EXTRA_ARGS[@]}"
