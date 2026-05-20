# Bolt's Performance Journal

## 2025-05-15 - Optimized YOLOX Post-processing via Quantized Domain Filtering
**Learning:** For TFLite models with large output tensors (like YOLOX with 8400 anchors), dequantizing the entire output before filtering is a significant bottleneck in Python. Filtering in the quantized domain (uint8) using NumPy boolean indexing before dequantization can yield a ~40x speedup in the post-processing function. Additionally, converting filtered NumPy arrays to Python lists before iterating over small sets (e.g., < 100 detections) is faster than direct NumPy indexing in the loop.
**Action:** Always check for opportunities to filter large quantized tensors before dequantization. Use `np.ceil(threshold / scale + zero_point)` to calculate the safe quantized threshold.
