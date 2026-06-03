## 2026-06-03 - Motion Detection Pipeline Optimization
**Learning:** Reordering `cv2.resize` and `cv2.cvtColor` in the motion detection pipeline (resizing the BGR image before grayscale conversion) results in a ~2.6x speedup for preprocessing. Additionally, using `float32` and direct multiplication instead of `float64` and `**2` for SSIM math yields a ~2.3x speedup.
**Action:** Always minimize the number of pixels processed by expensive operations (like color conversion) by resizing early in the pipeline. Use `float32` for image metrics where `float64` precision is not required.
