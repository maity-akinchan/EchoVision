## 2026-05-14 - Quantized Domain Filtering and cv2.countNonZero
**Learning:** Significant performance gains can be achieved on low-power hardware (like Pi Zero 2W) by filtering model outputs in the quantized domain before dequantization and using specialized OpenCV functions.
**Action:** Always check if filtering can be done before floating-point conversion in inference pipelines. Use `cv2.countNonZero` for binary image masks.
