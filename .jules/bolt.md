# Bolt's Performance Journal

## 2024-05-15 - Quantized Domain Filtering for YOLOX
**Learning:** For models with large output tensors (e.g., YOLOX with 8,400 boxes) running on resource-constrained hardware like the Pi Zero 2W, dequantizing the entire output is a massive CPU bottleneck. Filtering in the quantized (uint8) domain before dequantization and converting the small survivor set to Python lists for iteration reduces post-processing latency by ~83%.
**Action:** Always check for large output tensors in TFLite models and prioritize filtering in the quantized domain.

## 2024-05-15 - Fast Pixel Counting for Motion Detection
**Learning:** Using `np.sum()` on a binary thresholded image is significantly slower than `cv2.countNonZero()` on ARM-based edge devices. `cv2.countNonZero()` avoids the overhead of large-scale addition and is optimized for this specific task.
**Action:** Use `cv2.countNonZero()` instead of `np.sum()` or `np.count_nonzero()` for binary masks in vision pipelines.
