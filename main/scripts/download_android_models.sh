#!/usr/bin/env bash
# download_android_models.sh — Download YOLOv8n TFLite model for Android on-device inference
# Place this in main/scripts/ and run from the project root.

set -e
ASSETS_DIR="main/android/app/src/main/assets"
mkdir -p "$ASSETS_DIR"

YOLO_URL="https://github.com/ultralytics/assets/releases/download/v8.3.0/yolov8n_float32.tflite"
YOLO_FILE="$ASSETS_DIR/yolov8n_float32.tflite"

if [ -f "$YOLO_FILE" ]; then
    echo "YOLOv8n model already present at $YOLO_FILE"
else
    echo "Downloading YOLOv8n TFLite model (~6MB)..."
    curl -L "$YOLO_URL" -o "$YOLO_FILE"
    echo "Downloaded: $YOLO_FILE"
fi

echo "Android models ready."
