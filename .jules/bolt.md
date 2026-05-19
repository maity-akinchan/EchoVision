## 2025-05-15 - SSIM vs absdiff on Edge Hardware
**Learning:** SSIM is too computationally expensive for real-time motion detection on a Raspberry Pi Zero 2W, consuming significant CPU cycles that should be reserved for inference. Replacing it with `cv2.absdiff` and `cv2.countNonZero` provides a sufficient motion gate with negligible overhead.
**Action:** Use `cv2.absdiff` for motion detection in constrained edge environments.

## 2025-05-15 - Quantized Domain Filtering
**Learning:** Filtering TFLite model outputs (like YOLOX scores) in the quantized domain using NumPy indexing before dequantization provides a massive speedup (~20x) in the post-processing stage.
**Action:** Always filter raw tensors in the quantized domain when working with uint8/int8 models.
