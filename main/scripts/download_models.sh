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

# ── YOLOX (COCO 80-class, w8a8 quantized, ~9MB) ──────────────────────────────
download "yolox.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/yolox.tflite" \
    "$MODELS_DIR/yolox.tflite"

# ── MobileNetV3-Large (ImageNet 1000-class, float, ~22MB) ────────────────────
download "mobilenet_v3_large.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/mobilenet_v3_large.tflite" \
    "$MODELS_DIR/mobilenet_v3_large.tflite"

# ── RF-DETR (COCO 80-class, float, ~108MB) ───────────────────────────────────
download "rf_detr.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/rf_detr.tflite" \
    "$MODELS_DIR/rf_detr.tflite"

# ── FaceNet (512-d embedding, float, ~94MB) ───────────────────────────────────
download "facenet.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/facenet.tflite" \
    "$MODELS_DIR/facenet.tflite"

# ── GPT-2 64-token 8-bit (on-device LLM, ~125MB) ─────────────────────────────
download "gpt2_64-8bits.tflite" \
    "https://github.com/platinumoon/echovision-models/releases/download/v1.0.0/gpt2_64-8bits.tflite" \
    "$MODELS_DIR/gpt2_64-8bits.tflite"

# ── YOLOv8n (COCO 80-class, float32, ~6MB — Android standalone inference) ────
download "yolov8n_float32.tflite" \
    "https://github.com/ultralytics/assets/releases/download/v8.3.0/yolov8n_float32.tflite" \
    "$MODELS_DIR/yolov8n_float32.tflite"

# To add SHA256 verification, run the download once, then:
#   sha256sum main/models/*.tflite
# and pass the hashes as the 4th argument to download().

echo ""
echo "=== Model inventory ==="
MISSING=0
REQUIRED_MODELS=(
    "yolox.tflite:Edge+Android:Object detection (COCO 80-class)"
    "mobilenet_v3_large.tflite:Edge+Android:Image classification (1000-class)"
    "rf_detr.tflite:Edge+Android:Accurate detection (COCO 80-class)"
    "facenet.tflite:Android:Face recognition (512-d embeddings)"
    "gpt2_64-8bits.tflite:Android:On-device LLM (scene description)"
    "yolov8n_float32.tflite:Android:Standalone YOLO inference"
)

for entry in "${REQUIRED_MODELS[@]}"; do
    IFS=':' read -r filename platform desc <<< "$entry"
    if [ -f "$MODELS_DIR/$filename" ]; then
        size=$(du -sh "$MODELS_DIR/$filename" | cut -f1)
        echo "  [✓] $filename ($size) — $platform — $desc"
    else
        echo "  [✗] $filename — MISSING — $platform — $desc"
        MISSING=$((MISSING + 1))
    fi
done

echo ""
if [ "$MISSING" -gt 0 ]; then
    echo "⚠  $MISSING model(s) missing. Check download URLs or add manually to: $MODELS_DIR/"
    echo "   If using a private model repo, download models from the release page."
else
    echo "✓ All models present."
fi

echo ""
echo "Next steps:"
echo "  ./sync_models.sh android     # copy to Android assets before building"
echo "  ./sync_models.sh edge        # push edge models to Pi over SSH"
echo "  ./sync_models.sh all         # both android + edge"
