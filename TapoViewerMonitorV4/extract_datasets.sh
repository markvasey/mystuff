#!/bin/bash
# Exit on error
set -e

echo "=== Initializing Java 26 Environment ==="
export JAVA_HOME="/home/markvasey/.sdkman/candidates/java/26.0.1-tem"
if [ ! -d "$JAVA_HOME" ]; then
    echo "ERROR: JDK 26 not found at $JAVA_HOME"
    exit 1
fi
export PATH="$JAVA_HOME/bin:$PATH"

# Set CUDA library paths (matches run.sh: pip CUDA 12/cuDNN 9 + local lib + ollama CUDA 12 + CUDA 11.2)
export LD_LIBRARY_PATH="$HOME/.local/lib/python3.10/site-packages/nvidia/cufft/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cublas/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cuda_nvrtc/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cuda_runtime/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/cudnn/lib:$HOME/.local/lib/python3.10/site-packages/nvidia/nvjitlink/lib:$(pwd)/lib:/usr/local/lib/ollama/cuda_v12:/usr/lib/cuda-11.2/targets/x86_64-linux/lib:$LD_LIBRARY_PATH"

echo "=== Compiling Project (Test Scope) ==="
./mvnw -o test-compile --no-transfer-progress

echo "=== 1. Extracting Training Seizures (Label: 1) ==="
./mvnw -o exec:java -Dexec.classpathScope=test \
  -Dexec.mainClass=com.tapoviewer.cli.DatasetExtractor \
  -Dexec.args="TestVideos/Training_Calibration_Seizures 1"

echo "=== 2. Extracting Training Non-Seizures (Label: 0) ==="
./mvnw -o exec:java -Dexec.classpathScope=test \
  -Dexec.mainClass=com.tapoviewer.cli.DatasetExtractor \
  -Dexec.args="TestVideos/Training_Calibration_NonSeizures 0"

echo "=== 3. Extracting Evaluation Seizures (Label: 1) ==="
./mvnw -o exec:java -Dexec.classpathScope=test \
  -Dexec.mainClass=com.tapoviewer.cli.DatasetExtractor \
  -Dexec.args="TestVideos/Evaluation_Seizures 1"

echo "=== 4. Extracting Evaluation Non-Seizures (Label: 0) ==="
./mvnw -o exec:java -Dexec.classpathScope=test \
  -Dexec.mainClass=com.tapoviewer.cli.DatasetExtractor \
  -Dexec.args="TestVideos/Evaluation_NonSeizures 0"

echo "=== All Datasets Successfully Extracted! ==="
