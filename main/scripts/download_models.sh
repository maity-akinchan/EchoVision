#!/bin/bash
# EchoVision — download_models.sh
# Downloads model files that are NOT stored in git (licensing / size).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODELS_DIR="${SCRIPT_DIR}/../edge/models"

download() {
    local name="$1" url="$2" dest="$3" sha256="$4"
    if [ -f "$dest" ]; then
        echo "[✓] $name already present"
        return
    fi
    echo "Downloading $name…"
    wget -q --show-progress -O "$dest" "$url"
    actual=$(sha256sum "$dest" | awk '{print $1}')
    if [ "$actual" != "$sha256" ]; then
        echo "[✗] SHA256 mismatch for $name — removing"
        rm -f "$dest"
        exit 1
    fi
    echo "[✓] $name downloaded and verified"
}

mkdir -p "${MODELS_DIR}/yolox"
mkdir -p "${MODELS_DIR}/mobilenet_v3_large-tflite-float"

# ── YOLOX (COCO, w8a8 quantized, 9MB) ────────────────────────────────────────
# Source: Qualcomm AI Hub — Apache 2.0 licensed
# Update the URL + SHA256 to match your hosted model
download "YOLOX TFLite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/yolox.tflite" \
    "${MODELS_DIR}/yolox/yolox.tflite" \
    "REPLACE_WITH_ACTUAL_SHA256_OF_YOLOX_TFLITE"

# ── MobileFaceNet (Android, 112x112 → 192-d embedding, ~4MB) ─────────────────
# Needed by the Android FaceRecognitionEngine — will be bundled as asset
ANDROID_ASSETS="${SCRIPT_DIR}/../android/app/src/main/assets"
mkdir -p "$ANDROID_ASSETS"
download "MobileFaceNet TFLite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/mobilefacenet.tflite" \
    "${ANDROID_ASSETS}/mobilefacenet.tflite" \
    "REPLACE_WITH_ACTUAL_SHA256_OF_MOBILEFACENET_TFLITE"

echo ""
echo "=== All models downloaded ==="
echo "Note: Update SHA256 hashes above after uploading models to your GitHub Release."
