#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

if [[ -d "$HOME/.sdkman/candidates/java/26.0.1-tem" ]]; then
  export JAVA_HOME="$HOME/.sdkman/candidates/java/26.0.1-tem"
  export PATH="$JAVA_HOME/bin:$PATH"
fi

PORT="${PORT:-8082}"
URL="http://127.0.0.1:${PORT}/dashboard"
HEALTH_URL="http://127.0.0.1:${PORT}/api/summary"
JAR="$SCRIPT_DIR/target/network-explorer-0.1.0-SNAPSHOT.jar"

if [[ "${1:-}" == "--install-desktop" ]]; then
  mkdir -p "$HOME/.local/share/applications"
  TMP_DESKTOP="$(mktemp)"
  sed "s|__APP_DIR__|$SCRIPT_DIR|g" "$SCRIPT_DIR/NetworkExplorer.desktop" > "$TMP_DESKTOP"
  install -m 755 "$TMP_DESKTOP" "$HOME/.local/share/applications/NetworkExplorer.desktop"
  command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$HOME/.local/share/applications" 2>/dev/null || true
  if [[ -d "$HOME/Desktop" ]]; then
    install -m 755 "$TMP_DESKTOP" "$HOME/Desktop/NetworkExplorer.desktop"
    if [[ -z "${DBUS_SESSION_BUS_ADDRESS:-}" && -S "/run/user/$(id -u)/bus" ]]; then
      export DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$(id -u)/bus"
    fi
    command -v gio >/dev/null 2>&1 && gio set -t string "$HOME/Desktop/NetworkExplorer.desktop" metadata::trusted true 2>/dev/null || true
  fi
  rm -f "$TMP_DESKTOP"
  echo "Installed Network Explorer desktop & application launchers."
  exit 0
fi

mkdir -p logs data

# Build or refresh the executable JAR if missing or sources changed
if [[ ! -f "$JAR" ]] || [[ -n "$(find "$SCRIPT_DIR/src/main" "$SCRIPT_DIR/pom.xml" -newer "$JAR" 2>/dev/null || true)" ]]; then
  ./scripts/stop.sh >/dev/null 2>&1 || true
  ./mvnw package -DskipTests
fi

# Start background server if not already responding
if ! curl -fsS "$HEALTH_URL" >/dev/null 2>&1; then
  ./scripts/start.sh
  for _ in {1..60}; do
    if curl -fsS "$HEALTH_URL" >/dev/null 2>&1; then
      break
    fi
    sleep 0.25
  done
fi

if command -v xdg-open >/dev/null 2>&1; then
  xdg-open "$URL" >/dev/null 2>&1 &
fi
