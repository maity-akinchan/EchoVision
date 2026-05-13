## 2025-05-15 - Optimization of Motion Detection and YOLOX Post-processing
**Learning:** `cv2.countNonZero` is ~4-5x faster than `np.sum` on binary thresholded images for pixel counting. Additionally, filtering YOLOX detections in the quantized domain before dequantization provides an ~8x speedup in post-processing by avoiding floating-point math and memory allocation for rejected anchors.
**Action:** Always prioritize `cv2.countNonZero` for binary image statistics and implement quantized-domain filtering for TFLite models with large output tensors (like YOLOX's 8400 anchors).
