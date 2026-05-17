#!/usr/bin/env bash
# download_models.sh — Download model files to main/models/ (not stored in git due to size).
# After downloading, run: ./sync_models.sh android   (to copy to Android assets)
#                         ./sync_models.sh edge       (to push to Pi)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODELS_DIR="$SCRIPT_DIR/../models"
mkdir -p "$MODELS_DIR"

download() {
    local name="$1" url="$2" dest="$3" expected_hash="${4:-}"
    
    verify_hash() {
        if [ -n "$expected_hash" ]; then
            local actual_hash
            actual_hash=$(sha256sum "$dest" | awk '{print $1}')
            if [ "$actual_hash" != "$expected_hash" ]; then
                echo "[!] Hash mismatch for $name! Expected $expected_hash, got $actual_hash"
                rm -f "$dest"
                return 1
            fi
        fi
        return 0
    }

    if [ -f "$dest" ]; then
        if verify_hash; then
            echo "[✓] $name already present and verified"
            return
        else
            echo "[!] Existing $name failed verification. Re-downloading..."
        fi
    fi
    
    echo "Downloading $name…"
    curl -L --progress-bar -o "$dest" "$url"
    
    if verify_hash; then
        echo "[✓] $name downloaded and verified"
    else
        echo "[!] Failed to download valid $name"
        exit 1
    fi
}

# Note: Replace placeholders with actual SHA256 hashes for production
# ── YOLOX (COCO 80-class, w8a8 quantized, ~9MB) ──────────────────────────────
download "yolox.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/yolox.tflite" \
    "$MODELS_DIR/yolox.tflite" \
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" # placeholder

# ── MobileNetV3-Large (ImageNet 1000-class, float, ~22MB) ────────────────────
download "mobilenet_v3_large.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/mobilenet_v3_large.tflite" \
    "$MODELS_DIR/mobilenet_v3_large.tflite" \
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" # placeholder

# ── RF-DETR (COCO 80-class, float, ~108MB) ───────────────────────────────────
download "rf_detr.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/rf_detr.tflite" \
    "$MODELS_DIR/rf_detr.tflite" \
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" # placeholder

# ── FaceNet (512-d embedding, float, ~94MB) ───────────────────────────────────
download "facenet.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/facenet.tflite" \
    "$MODELS_DIR/facenet.tflite" \
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" # placeholder

# ── GPT-2 64-token 8-bit (on-device LLM, ~125MB) ─────────────────────────────
download "gpt2_64-8bits.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/gpt2_64-8bits.tflite" \
    "$MODELS_DIR/gpt2_64-8bits.tflite" \
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855" # placeholder

echo ""
echo "=== All models in $MODELS_DIR ==="
echo "Next steps:"
echo "  ./sync_models.sh android     # copy to Android assets before building"
echo "  ./sync_models.sh edge        # push edge models to Pi over SSH"
