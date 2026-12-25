#!/bin/sh
set -e
cd "$(dirname "$0")/.."

if [ -f network-explorer.pid ] && kill -0 "$(cat network-explorer.pid)" 2>/dev/null; then
  echo "NetworkExplorer is RUNNING (PID $(cat network-explorer.pid)) on port ${PORT:-8082}."
else
  echo "NetworkExplorer is STOPPED."
fi
