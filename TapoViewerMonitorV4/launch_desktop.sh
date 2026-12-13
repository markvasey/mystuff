#!/bin/bash
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

LOG_FILE="/tmp/tapoviewer-desktop.log"
exec > >(tee -a "$LOG_FILE") 2>&1
echo "=== [$(date '+%Y-%m-%d %H:%M:%S')] Launching TapoViewerMonitor V4 ==="

# 1. Set JDK 26 Environment
export JAVA_HOME="/home/markvasey/.sdkman/candidates/java/26.0.1-tem"
if [ ! -d "$JAVA_HOME" ]; then
    echo "ERROR: JDK 26 not found at $JAVA_HOME" >&2
    exit 1
fi
export PATH="$JAVA_HOME/bin:$PATH"

# 2. Set CUDA library paths (matches run.sh)
export LD_LIBRARY_PATH="$HOME/.local/lib/python3.10/site-packages/nvidia/cufft/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cublas/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cuda_nvrtc/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cuda_runtime/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cudnn/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/nvjitlink/lib:$SCRIPT_DIR/lib:/usr/local/lib/ollama/cuda_v12:/usr/lib/cuda-11.2/targets/x86_64-linux/lib:$LD_LIBRARY_PATH"

# 3. Compile native CUDA library if missing
if [ ! -f "$SCRIPT_DIR/libseizure_cuda.so" ]; then
    make -C src/main/native
fi

# 4. Ensure target directory exists and is ignored by Dropbox
mkdir -p target
python3 -c "import os; os.setxattr('target', 'user.com.dropbox.ignored', b'1')" 2>/dev/null || true

# 5. Build shaded dependency JAR only if missing or pom.xml changed; otherwise do a fast incremental compile
if [ ! -f "target/TapoViewer.jar" ] || [ "pom.xml" -nt "target/TapoViewer.jar" ]; then
    echo "Packaging target/TapoViewer.jar..."
    ./mvnw -o package -DskipTests || ./mvnw package -DskipTests
elif [ ! -d "target/classes" ] || [ -n "$(find src/main/java -newer target/classes/com/tapoviewer/TapoViewerMonitorApp.class -print -quit 2>/dev/null)" ]; then
    echo "Incremental compile..."
    ./mvnw -o compile --no-transfer-progress || ./mvnw compile --no-transfer-progress
fi

# 6. Launch Application (target/classes takes precedence over TapoViewer.jar for instant rebuilds)
exec java --add-modules jdk.incubator.vector \
     --enable-native-access ALL-UNNAMED \
     -Djava.library.path="$SCRIPT_DIR" \
     -cp "$SCRIPT_DIR/target/classes:$SCRIPT_DIR/target/TapoViewer.jar" \
     com.tapoviewer.TapoViewerMonitorApp "$@"
