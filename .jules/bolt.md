## 2026-05-25 - SSIM Optimization on Pi Zero 2W
**Learning:** Structural Similarity Index (SSIM) calculation using float64 and exponentiation (**2) is a significant bottleneck in motion detection on low-power ARM devices like the Raspberry Pi Zero 2W. Switching to float32 and direct multiplication provides a ~3.3x speedup with negligible impact on accuracy for motion gating.
**Action:** Use float32 precision and direct multiplication for image processing filters and similarity metrics in the edge component.

## 2026-05-25 - Repository Hygiene for Bolt Agent
**Learning:** Temporary benchmarking scripts, mock packages used for local verification, and __pycache__ directories can easily "pollute" a performance PR if not explicitly removed before submission.
**Action:** Always clean up all local verification artifacts and verify the staging area before finalizing a PR.
