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

# 5. Build shaded dependency JAR only if missing, unshaded/corrupt (< 50 MB), or pom.xml changed;
#    use flock so rapid double-clicks on the desktop icon never race against a half-written JAR.
(
    if ! flock -n 200; then
        echo "Another build is already in progress; waiting..."
        command -v notify-send >/dev/null && notify-send "TapoViewerMonitor V4" "Build already in progress — waiting for it to finish..." || true
        flock -x 200
    fi
    JAR_SIZE=$(stat -c%s "target/TapoViewer.jar" 2>/dev/null || echo 0)
    if [ ! -f "target/TapoViewer.jar" ] || [ "$JAR_SIZE" -lt 52428800 ] || [ "pom.xml" -nt "target/TapoViewer.jar" ]; then
        echo "Packaging target/TapoViewer.jar..."
        command -v notify-send >/dev/null && notify-send "TapoViewerMonitor V4" "Rebuilding dependencies after update (~1-2 min)..." || true
        ./mvnw -o package -DskipTests || ./mvnw package -DskipTests
    elif [ ! -f "target/classes/com/tapoviewer/TapoViewerMonitorApp.class" ] || [ -n "$(find src/main/java src/main/resources -type f -newer target/classes/com/tapoviewer/TapoViewerMonitorApp.class -print -quit 2>/dev/null)" ]; then
        echo "Incremental compile..."
        ./mvnw -o compile --no-transfer-progress || ./mvnw compile --no-transfer-progress
        touch target/classes/com/tapoviewer/TapoViewerMonitorApp.class
    fi
) 200>/tmp/tapoviewer-build.lock

# 6. Launch Application (target/classes takes precedence over TapoViewer.jar for instant rebuilds)
#    - systemd-inhibit blocks OS s2idle suspend while monitoring (screen still locks/blanks for privacy)
#    - -Dsun.java2d.xrender=false avoids X11/NVIDIA DPMS lock/wake EDT blit freezes
JAVA_CMD=(
    java --add-modules jdk.incubator.vector
    --enable-native-access ALL-UNNAMED
    -Dsun.java2d.xrender=false
    -Djava.library.path="$SCRIPT_DIR"
    -cp "$SCRIPT_DIR/target/classes:$SCRIPT_DIR/target/TapoViewer.jar"
    com.tapoviewer.TapoViewerMonitorApp "$@"
)

if command -v systemd-inhibit >/dev/null 2>&1; then
    exec systemd-inhibit --what=sleep --who="TapoViewerMonitor V4" \
         --why="Active seizure monitoring" --mode=block "${JAVA_CMD[@]}"
else
    exec "${JAVA_CMD[@]}"
fi
