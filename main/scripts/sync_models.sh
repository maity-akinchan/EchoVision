#!/usr/bin/env bash
# sync_models.sh — Single source of truth: main/models/
#
# Usage:
#   ./sync_models.sh android          # Copy models to Android assets (required before build)
#   ./sync_models.sh edge [host]      # Push edge models to Pi over scp (default host: echovision.local)
#   ./sync_models.sh edge-adb         # Push edge models to Pi via adb (USB)
#   ./sync_models.sh all [host]       # Both android + edge
#
# Models in main/models/:
#   yolox.tflite              — Edge + Android (object detection)
#   mobilenet_v3_large.tflite — Edge + Android (classification)
#   rf_detr.tflite            — Edge + Android (detection, accurate)
#   facenet.tflite            — Android only  (face recognition)
#   gpt2_64-8bits.tflite      — Android only  (on-device LLM)
#
# Labels in main/models/:
#   yolox_labels.txt, mobilenet_v3_large_labels.txt, rf_detr_labels.txt
#   facenet_labels.txt, gpt2_labels.txt

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODELS_DIR="$SCRIPT_DIR/../models"
ASSETS_DIR="$SCRIPT_DIR/../android/app/src/main/assets"
EDGE_MODELS_PATH="${EDGE_MODELS_PATH:-/home/dietpi/EchoVision/main/models}"  # destination on DietPi

# Models needed on Android (assets)
ANDROID_MODELS=(
    yolox.tflite
    mobilenet_v3_large.tflite
    rf_detr.tflite
    facenet.tflite
    gpt2_64-8bits.tflite
    yolov8n_float32.tflite
    densenet121.tflite
    face_attrib_net.tflite
    gear_guard_net.tflite
    yolo11n_float16.tflite
    yolo26n_float16.tflite
    yolo26n_float32.tflite
    mediapipe_canned_gesture_classifier.tflite
    mediapipe_hand_landmark_detector.tflite
    mediapipe_palm_detector.tflite
)
ANDROID_LABELS=(
    yolox_labels.txt
    yolo11n_float16_labels.txt
    mobilenet_v3_large_labels.txt
    rf_detr_labels.txt
    facenet_labels.txt
    gpt2_labels.txt
    densenet121_labels.txt
    gear_guard_net_labels.txt
)

# Models needed on edge device (Pi)
EDGE_MODELS=(
    yolox.tflite
    mobilenet_v3_large.tflite
    rf_detr.tflite
    densenet121.tflite
    face_attrib_net.tflite
    gear_guard_net.tflite
    yolo11n_float16.tflite
    yolo26n_float16.tflite
    yolo26n_float32.tflite
    mediapipe_canned_gesture_classifier.tflite
    mediapipe_hand_landmark_detector.tflite
    mediapipe_palm_detector.tflite
)
EDGE_LABELS=(
    yolox_labels.txt
    yolo11n_float16_labels.txt
    mobilenet_v3_large_labels.txt
    rf_detr_labels.txt
    densenet121_labels.txt
    gear_guard_net_labels.txt
)

sync_android() {
    echo "=== Syncing models to Android assets ==="
    mkdir -p "$ASSETS_DIR"

    # Download GPT-2 tokenizer files if missing (needed by LocalLlmProcessor)
    for tok_file in gpt2_vocab.json gpt2_merges.txt; do
        dst="$ASSETS_DIR/$tok_file"
        if [ ! -f "$dst" ]; then
            echo "  Downloading $tok_file…"
            base_name="${tok_file#gpt2_}"  # vocab.json or merges.txt
            curl -sL "https://huggingface.co/openai-community/gpt2/raw/main/$base_name" -o "$dst"
            echo "  [OK]   $tok_file"
        fi
    done

    for f in "${ANDROID_MODELS[@]}" "${ANDROID_LABELS[@]}"; do
        src="$MODELS_DIR/$f"
        dst="$ASSETS_DIR/$f"
        if [ ! -f "$src" ]; then
            echo "  [SKIP] $f — not found in main/models/"
            continue
        fi
        if [ -f "$dst" ] && [ "$src" -nt "$dst" ] || [ ! -f "$dst" ]; then
            cp "$src" "$dst"
            echo "  [OK]   $f → assets/"
        else
            echo "  [UP]   $f already up to date"
        fi
    done
    echo "Android assets ready."
}

sync_edge_scp() {
    local host="${1:-echovision.local}"
    [[ "$EDGE_MODELS_PATH" =~ ^/[A-Za-z0-9_./-]+$ ]] || exit 2
    echo "=== Pushing edge models to DietPi at $host ==="
    ssh "dietpi@$host" "mkdir -p $EDGE_MODELS_PATH"
    for f in "${EDGE_MODELS[@]}" "${EDGE_LABELS[@]}"; do
        src="$MODELS_DIR/$f"
        if [ ! -f "$src" ]; then
            echo "  [SKIP] $f — not found"
            continue
        fi
        echo "  Pushing $f…"
        scp "$src" "dietpi@$host:$EDGE_MODELS_PATH/$f.part"
        ssh "dietpi@$host" "mv $EDGE_MODELS_PATH/$f.part $EDGE_MODELS_PATH/$f"
        echo "  [OK]   $f"
    done
    echo "Edge models synced to $host:$EDGE_MODELS_PATH"
}

sync_edge_adb() {
    echo "=== Pushing edge models to Pi via adb ==="
    if ! adb devices | grep -q "device$"; then
        echo "ERROR: No device connected via adb."
        exit 1
    fi
    adb shell "mkdir -p $EDGE_MODELS_PATH" 2>/dev/null || true
    for f in "${EDGE_MODELS[@]}" "${EDGE_LABELS[@]}"; do
        src="$MODELS_DIR/$f"
        if [ ! -f "$src" ]; then
            echo "  [SKIP] $f — not found"
            continue
        fi
        echo "  Pushing $f…"
        adb push "$src" "$EDGE_MODELS_PATH/$f"
    done
    echo "Edge models synced via adb."
}

case "${1:-}" in
    android)   sync_android ;;
    edge)      sync_edge_scp "${2:-}" ;;
    edge-adb)  sync_edge_adb ;;
    all)       sync_android; sync_edge_scp "${2:-}" ;;
    *)
        echo "Usage: $0 {android|edge [host]|edge-adb|all [host]}"
        exit 1
        ;;
esac
