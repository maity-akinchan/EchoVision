#!/usr/bin/env bash
# setup_local_llm.sh — Push Gemma-3 1B INT4 model to Android device for on-device LLM inference.
# Requires: adb, huggingface-cli (pip install huggingface_hub)
# Model: google/gemma-3-1b-it (INT4 quantized .task format)
# Device requirement: ~4GB RAM, Android 10+, preferably Pixel 8 / Samsung S23+

set -e

MODEL_DIR="/tmp/gemma3_llm"
DEVICE_PATH="/data/local/tmp/llm"
MODEL_FILE="gemma3-1b-it-int4.task"

echo "=== EchoVision Local LLM Setup ==="
echo "This will download Gemma-3 1B INT4 (~1.5GB) and push it to your Android device."
echo ""

# Check adb
if ! command -v adb &>/dev/null; then
    echo "ERROR: adb not found. Install Android SDK platform-tools."
    exit 1
fi

# Check device connected
if ! adb devices | grep -q "device$"; then
    echo "ERROR: No Android device connected. Connect via USB with USB debugging enabled."
    exit 1
fi

mkdir -p "$MODEL_DIR"

# Download model if not present
if [ ! -f "$MODEL_DIR/$MODEL_FILE" ]; then
    echo "Downloading Gemma-3 1B INT4 model..."
    if command -v huggingface-cli &>/dev/null; then
        huggingface-cli download google/gemma-3-1b-it-litert-preview "$MODEL_FILE" \
            --local-dir "$MODEL_DIR"
    else
        echo "huggingface-cli not found. Install with: pip install huggingface_hub"
        echo "Then run: huggingface-cli download google/gemma-3-1b-it-litert-preview $MODEL_FILE --local-dir $MODEL_DIR"
        exit 1
    fi
fi

# Push to device
echo "Pushing model to device at $DEVICE_PATH/$MODEL_FILE..."
adb shell rm -rf "$DEVICE_PATH"
adb shell mkdir -p "$DEVICE_PATH"
adb push "$MODEL_DIR/$MODEL_FILE" "$DEVICE_PATH/$MODEL_FILE"

echo ""
echo "Done! Model pushed to $DEVICE_PATH/$MODEL_FILE"
echo "Restart EchoVision app — Local LLM will activate automatically."
