# Bolt's Performance Journal

## 2025-05-15 - YOLOX Quantized Domain Filtering
**Learning:** Post-processing high-anchor detectors like YOLOX (8400 detections) in Python is extremely slow when dequantizing all outputs before filtering. Dequantizing thousands of boxes/scores creates many short-lived NumPy arrays and Python floats, causing a major bottleneck.
**Action:** Always filter raw tensors in the quantized domain using a pre-calculated integer threshold and NumPy boolean indexing. This avoids ~99.9% of dequantization work and de-referencing in the detection loop.
