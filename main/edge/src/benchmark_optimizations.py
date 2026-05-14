
import time
import numpy as np
import cv2
import os
import json

def dequantize(tensor, qp: dict) -> np.ndarray:
    scale      = qp.get("scales",      [qp.get("scale",      1.0)])[0]
    zero_point = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
    return (tensor.astype(np.float32) - zero_point) * scale

def baseline_has_motion(prev_frame, gray):
    delta = cv2.absdiff(prev_frame, gray)
    thresh = cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]
    score = float(np.sum(thresh))
    return score > 8000

def optimized_has_motion(prev_frame, gray):
    delta = cv2.absdiff(prev_frame, gray)
    thresh = cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]
    count = cv2.countNonZero(thresh)
    return count > (8000 / 255)

def baseline_process_yolox_outputs(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels):
    boxes_dq  = dequantize(boxes_raw,  boxes_q)[0]   # [8400, 4]
    scores_dq = dequantize(scores_raw, scores_q)[0]  # [8400]
    class_ids = class_idx_raw[0].astype(np.int32)          # [8400]

    detections = []
    for i in range(len(scores_dq)):
        score = float(scores_dq[i])
        if score < 0.45:
            continue

        cid = int(class_ids[i])
        label = labels[cid] if cid < len(labels) else "unknown"

        cx, cy, w, h = boxes_dq[i]
        xmin = max(0.0, (cx - w / 2) / 640.0)
        xmax = min(1.0, (cx + w / 2) / 640.0)
        ymin = max(0.0, (cy - h / 2) / 640.0)
        ymax = min(1.0, (cy + h / 2) / 640.0)

        if xmax <= xmin or ymax <= ymin:
            continue

        bw = xmax - xmin
        bh = ymax - ymin
        cx_n = xmin + bw / 2

        direction = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
        if bh > 0.5:   proximity = "very close"
        elif bh > 0.3: proximity = "close"
        elif bh > 0.15:proximity = "near"
        else:           proximity = "far"

        detections.append({
            "label":      label,
            "direction":  direction,
            "proximity":  proximity,
            "confidence": round(score, 3),
            "box":        [round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)],
        })
    return detections

def optimized_process_yolox_outputs(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels):
    # Quantized threshold
    scale = scores_q.get("scales", [scores_q.get("scale", 1.0)])[0]
    zero_point = scores_q.get("zero_points", [scores_q.get("zero_point", 0)])[0]
    q_threshold = int(np.ceil(0.45 / scale + zero_point))

    # Masking in quantized domain
    mask = scores_raw[0] >= q_threshold
    if not np.any(mask):
        return []

    # Filtered quantized values
    scores_filt_q = scores_raw[0][mask]
    boxes_filt_q = boxes_raw[0][mask]
    class_ids_filt = class_idx_raw[0][mask]

    # Dequantize only what's needed
    scores_dq = (scores_filt_q.astype(np.float32) - zero_point) * scale

    b_scale = boxes_q.get("scales", [boxes_q.get("scale", 1.0)])[0]
    b_zero_point = boxes_q.get("zero_points", [boxes_q.get("zero_point", 0)])[0]
    boxes_dq = (boxes_filt_q.astype(np.float32) - b_zero_point) * b_scale

    detections = []
    scores_dq_list = scores_dq.tolist()
    boxes_dq_list = boxes_dq.tolist()
    class_ids_filt_list = class_ids_filt.tolist()

    for i in range(len(scores_dq_list)):
        score = scores_dq_list[i]
        cid = int(class_ids_filt_list[i])
        label = labels[cid] if cid < len(labels) else "unknown"

        cx, cy, w, h = boxes_dq_list[i]
        xmin = max(0.0, (cx - w / 2) / 640.0)
        xmax = min(1.0, (cx + w / 2) / 640.0)
        ymin = max(0.0, (cy - h / 2) / 640.0)
        ymax = min(1.0, (cy + h / 2) / 640.0)

        if xmax <= xmin or ymax <= ymin:
            continue

        bw = xmax - xmin
        bh = ymax - ymin
        cx_n = xmin + bw / 2

        direction = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
        if bh > 0.5:   proximity = "very close"
        elif bh > 0.3: proximity = "close"
        elif bh > 0.15:proximity = "near"
        else:           proximity = "far"

        detections.append({
            "label":      label,
            "direction":  direction,
            "proximity":  proximity,
            "confidence": round(score, 3),
            "box":        [round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)],
        })
    return detections

def run_benchmarks():
    print("--- Benchmarking Motion Detection ---")
    prev_frame = np.random.randint(0, 256, (480, 640), dtype=np.uint8)
    gray = np.random.randint(0, 256, (480, 640), dtype=np.uint8)

    iters = 100
    start = time.time()
    for _ in range(iters):
        baseline_has_motion(prev_frame, gray)
    baseline_time = (time.time() - start) / iters
    print(f"Baseline has_motion: {baseline_time:.6f}s")

    start = time.time()
    for _ in range(iters):
        optimized_has_motion(prev_frame, gray)
    optimized_time = (time.time() - start) / iters
    print(f"Optimized has_motion: {optimized_time:.6f}s")
    print(f"Improvement: {baseline_time / optimized_time:.2f}x")

    # Assert correctness
    assert baseline_has_motion(prev_frame, gray) == optimized_has_motion(prev_frame, gray)

    print("\n--- Benchmarking YOLOX Post-processing ---")
    boxes_raw = np.random.randint(0, 256, (1, 8400, 4), dtype=np.uint8)
    scores_raw = np.random.randint(0, 256, (1, 8400), dtype=np.uint8)
    class_idx_raw = np.random.randint(0, 80, (1, 8400), dtype=np.uint8)

    # Set a few scores high to trigger dequantization
    scores_raw[0, :10] = 200

    boxes_q = {"scale": 4.415665626525879, "zero_point": 51}
    scores_q = {"scale": 0.0038128476589918137, "zero_point": 0}
    labels = [str(i) for i in range(80)]

    iters = 1000
    start = time.time()
    for _ in range(iters):
        baseline_process_yolox_outputs(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)
    baseline_time = (time.time() - start) / iters
    print(f"Baseline YOLOX: {baseline_time:.6f}s")

    start = time.time()
    for _ in range(iters):
        optimized_process_yolox_outputs(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)
    optimized_time = (time.time() - start) / iters
    print(f"Optimized YOLOX: {optimized_time:.6f}s")
    print(f"Improvement: {baseline_time / optimized_time:.2f}x")

    # Assert correctness
    res_baseline = baseline_process_yolox_outputs(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)
    res_optimized = optimized_process_yolox_outputs(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)

    # Simple check for equality
    assert len(res_baseline) == len(res_optimized)
    for i in range(len(res_baseline)):
        assert res_baseline[i]["label"] == res_optimized[i]["label"]
        assert res_baseline[i]["confidence"] == res_optimized[i]["confidence"]
        assert res_baseline[i]["box"] == res_optimized[i]["box"]

if __name__ == "__main__":
    run_benchmarks()
