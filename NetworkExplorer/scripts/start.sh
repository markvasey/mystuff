#!/bin/sh
set -e
cd "$(dirname "$0")/.."
if [ -z "${JAVA_HOME:-}" ] && [ -d "$HOME/.sdkman/candidates/java/26.0.1-tem" ]; then
  export JAVA_HOME="$HOME/.sdkman/candidates/java/26.0.1-tem"
elif [ -d "$HOME/.sdkman/candidates/java/26.0.1-tem" ]; then
  export JAVA_HOME="$HOME/.sdkman/candidates/java/26.0.1-tem"
fi
export PATH="$JAVA_HOME/bin:$PATH"
mkdir -p logs data

JAR="target/network-explorer-0.1.0-SNAPSHOT.jar"

if [ -f network-explorer.pid ] && kill -0 "$(cat network-explorer.pid)" 2>/dev/null; then
  echo "NetworkExplorer is already running (PID $(cat network-explorer.pid))."
  exit 0
fi

if [ ! -f "$JAR" ]; then
  ./mvnw package -DskipTests
fi

if [ -z "${DBUS_SESSION_BUS_ADDRESS:-}" ] && [ -S "/run/user/$(id -u)/bus" ]; then
  export DBUS_SESSION_BUS_ADDRESS="unix:path=/run/user/$(id -u)/bus"
fi

nohup "$JAVA_HOME/bin/java" --enable-native-access=ALL-UNNAMED -jar "$JAR" > logs/network-explorer.log 2>&1 &
echo $! > network-explorer.pid
echo "Started NetworkExplorer (PID $(cat network-explorer.pid)) -> http://127.0.0.1:${PORT:-8082}/dashboard"
