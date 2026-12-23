#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PRIMES_DIR="$(cd "$SCRIPT_DIR/.." && pwd)/primes"
W30_FILE="$PRIMES_DIR/primes.w30"

for arg in "$@"; do
    case "$arg" in
        -h|--help|--start|--clean|start|clean)
            exec python3 "$SCRIPT_DIR/findPrimes6.py" "$@"
            ;;
    esac
done

if [[ -f "$W30_FILE" ]]; then
    exec python3 "$SCRIPT_DIR/findPrimes6.py" "$W30_FILE" "$@"
else
    exec python3 "$SCRIPT_DIR/findPrimes6.py" "$@"
fi
