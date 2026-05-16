## 2026-05-16 - Optimizing YOLOX post-processing on Pi Zero
**Learning:** Filtering TFLite model outputs in the quantized domain using NumPy indexing before dequantization, combined with converting filtered results to Python lists for iteration, yielded a ~6.7x speedup in post-processing. This avoids performing expensive floating-point dequantization on all 8,400 detection anchors.
**Action:** Always prioritize quantized-domain filtering for high-density model outputs (like object detection boxes/scores) on resource-constrained edge hardware.
