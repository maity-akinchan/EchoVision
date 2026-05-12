# Bolt Performance Journal

## 2026-05-12 - Journal Initialized
**Learning:** Initializing the Bolt performance journal.
**Action:** Ready to hunt for bottlenecks in EchoVision.

## 2026-05-12 - Quantized Domain Filtering
**Learning:** For TFLite models with large output shapes (e.g., YOLOX's 8400 detections), dequantizing all candidates is a major CPU bottleneck on edge hardware. Filtering in the quantized (uint8) domain using NumPy indexing before dequantization provides a ~25x speedup for sparse detections.
**Action:** Always check if model output filtering can be performed in the quantized domain before dequantizing the entire output array.

## 2026-05-12 - OpenCV Pixel Counting
**Learning:** `cv2.countNonZero` is significantly faster (~4-5x) than `np.sum` on binary thresholded images for motion detection on Raspberry Pi.
**Action:** Prefer `cv2.countNonZero` for counting active pixels in computer vision pipelines.
