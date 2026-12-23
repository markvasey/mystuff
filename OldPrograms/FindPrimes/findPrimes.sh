#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PRIMES_DIR="$(cd "$SCRIPT_DIR/.." && pwd)/primes"

for arg in "$@"; do
    case "$arg" in
        -h|--help|--start|--clean|start|clean)
            exec python3 "$SCRIPT_DIR/findPrimes6.py" "$@"
            ;;
    esac
done

shopt -s nullglob
snapshots=("$PRIMES_DIR"/primes-*.txt)
shopt -u nullglob

if (( ${#snapshots[@]} > 0 )); then
    latest_file="${snapshots[${#snapshots[@]}-1]}"
    exec python3 "$SCRIPT_DIR/findPrimes6.py" "$latest_file" "$@"
else
    exec python3 "$SCRIPT_DIR/findPrimes6.py" "$@"
fi
