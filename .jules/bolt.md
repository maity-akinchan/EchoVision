# Bolt's Performance Journal

## 2025-05-15 - Quantized Domain Filtering for TFLite Models
**Learning:** Performing confidence threshold filtering on raw `uint8` tensors before dequantization avoids thousands of floating-point operations. In this codebase, filtering the YOLOX 8400 anchor boxes in the quantized domain resulted in a ~6x speedup (from ~131ms to ~21ms) for post-processing.
**Action:** Always check if TFLite model outputs can be filtered using NumPy boolean indexing in their raw quantized form before calling dequantization helpers.

## 2025-05-15 - Optimized Pixel Counting for Motion Detection
**Learning:** `cv2.countNonZero` is significantly faster than `np.sum` for counting pixels in a binary mask (result of `cv2.threshold`) on edge hardware. For a 640x480 frame, it provided a ~1.34x speedup for the motion detection step.
**Action:** Use `cv2.countNonZero` instead of `np.sum` or `np.count_nonzero` when working with OpenCV binary images.
