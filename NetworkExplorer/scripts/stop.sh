#!/bin/sh
set -e
cd "$(dirname "$0")/.."

if [ ! -f network-explorer.pid ]; then
  echo "No PID file found."
  exit 0
fi

PID="$(cat network-explorer.pid)"
if kill -0 "$PID" 2>/dev/null; then
  kill "$PID"
  echo "Stopped NetworkExplorer (PID $PID)."
else
  echo "Process $PID is not running."
fi
rm -f network-explorer.pid
