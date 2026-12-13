#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"

export JAVA_HOME=/home/markvasey/.sdkman/candidates/java/26.0.1-tem
export PATH=$JAVA_HOME/bin:$PATH

JAR_PATH="$SCRIPT_DIR/target/whatsapp-service-1.0-SNAPSHOT.jar"
if [ ! -f "$JAR_PATH" ]; then
    echo "JAR not found at $JAR_PATH. Build first with: ./mvnw package" >&2
    exit 1
fi

exec java -jar "$JAR_PATH" "$@"
