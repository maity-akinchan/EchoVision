# Bolt's Performance Journal

## 2025-05-15 - [Motion Pipeline Optimization]
**Learning:** In the motion detection pipeline, calling `cv2.resize` before `cv2.cvtColor` is significantly faster (~2.5x in this environment) than the reverse. This is because color conversion is computationally expensive on high-resolution frames, and resizing first reduces the number of pixels to be converted by over 98% (from 1280x720 to 160x90).

**Action:** Always prioritize spatial reduction (resizing) before depth/color reduction (grayscale conversion) when preprocessing high-resolution video streams for motion or gate analysis.
