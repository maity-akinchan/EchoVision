
import numpy as np
import cv2
import time

def dequantize(tensor, qp: dict) -> np.ndarray:
    scale      = qp.get("scales",      [qp.get("scale",      1.0)])[0]
    zero_point = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
    return (tensor.astype(np.float32) - zero_point) * scale

def process_yolox_outputs_baseline(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q):
    boxes_dq  = dequantize(boxes_raw,  boxes_q)[0]   # [8400, 4]
    scores_dq = dequantize(scores_raw, scores_q)[0]  # [8400]
    class_ids = class_idx_raw[0].astype(np.int32)    # [8400]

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

def process_yolox_outputs_optimized(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q):
    # Quantized threshold filtering
    s_scale = scores_q.get("scales", [scores_q.get("scale", 1.0)])[0]
    s_zero  = scores_q.get("zero_points", [scores_q.get("zero_point", 0)])[0]

    # score = (raw - zero) * scale
    # raw = score / scale + zero
    threshold_q = int(np.ceil(0.45 / s_scale + s_zero))

    # Fast filtering in quantized domain
    keep_indices = np.where(scores_raw[0] >= threshold_q)[0]

    if len(keep_indices) == 0:
        return []

    # Only dequantize what we need
    scores_keep_raw = scores_raw[0][keep_indices]
    boxes_keep_raw = boxes_raw[0][keep_indices]
    class_ids_keep = class_idx_raw[0][keep_indices].astype(np.int32)

    scores_dq = (scores_keep_raw.astype(np.float32) - s_zero) * s_scale

    b_scale = boxes_q.get("scales", [boxes_q.get("scale", 1.0)])[0]
    b_zero  = boxes_q.get("zero_points", [boxes_q.get("zero_point", 0)])[0]
    boxes_dq = (boxes_keep_raw.astype(np.float32) - b_zero) * b_scale

    detections = []
    for i in range(len(scores_dq)):
        score = float(scores_dq[i])
        # Re-check float threshold because of np.ceil
        if score < 0.45:
            continue

        cid = int(class_ids_keep[i])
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

def has_motion_baseline(delta):
    score = float(np.sum(cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]))
    return score > 8000

def has_motion_optimized(delta):
    # cv2.countNonZero is much faster than np.sum on a binary image
    thresh = cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]
    score = cv2.countNonZero(thresh)
    # Original threshold was 8000 on sum of 255s.
    # 8000 / 255 = 31.37 pixels.
    return score > (8000 / 255)

def run_benchmarks():
    # Setup data
    np.random.seed(42)
    # Use realistic data where most scores are low
    boxes_raw = np.random.randint(0, 255, (1, 8400, 4), dtype=np.uint8)
    scores_raw = np.random.randint(0, 50, (1, 8400), dtype=np.uint8)
    # Add a few high scores
    scores_raw[0, :10] = np.random.randint(200, 255, (10,), dtype=np.uint8)

    class_idx_raw = np.random.randint(0, 80, (1, 8400), dtype=np.uint8)
    labels = [f"label_{i}" for i in range(80)]
    boxes_q = {"scale": 4.415, "zero_point": 51}
    scores_q = {"scale": 0.0038, "zero_point": 0}

    # Verify process_yolox_outputs
    res_b = process_yolox_outputs_baseline(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)
    res_o = process_yolox_outputs_optimized(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)
    assert res_b == res_o, f"Detections mismatch! Baseline: {len(res_b)}, Optimized: {len(res_o)}"
    print("✓ YOLOX optimization results verified")

    # Benchmark process_yolox_outputs
    n_iters = 1000
    start = time.time()
    for _ in range(n_iters):
        process_yolox_outputs_baseline(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)
    end = time.time()
    print(f"Baseline YOLOX: {(end-start)/n_iters*1000:.4f} ms/iter")

    start = time.time()
    for _ in range(n_iters):
        process_yolox_outputs_optimized(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)
    end = time.time()
    print(f"Optimized YOLOX: {(end-start)/n_iters*1000:.4f} ms/iter")

    # Verify has_motion
    delta = np.random.randint(0, 255, (480, 640), dtype=np.uint8)
    res_b = has_motion_baseline(delta)
    res_o = has_motion_optimized(delta)
    assert res_b == res_o, "Motion detection mismatch!"
    print("✓ Motion optimization results verified")

    # Benchmark has_motion
    start = time.time()
    for _ in range(n_iters):
        has_motion_baseline(delta)
    end = time.time()
    print(f"Baseline has_motion: {(end-start)/n_iters*1000:.4f} ms/iter")

    start = time.time()
    for _ in range(n_iters):
        has_motion_optimized(delta)
    end = time.time()
    print(f"Optimized has_motion: {(end-start)/n_iters*1000:.4f} ms/iter")

if __name__ == "__main__":
    run_benchmarks()
