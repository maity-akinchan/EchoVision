import cv2
import numpy as np
import time
import json

def dequantize(tensor, qp: dict) -> np.ndarray:
    scale      = qp.get("scales",      [qp.get("scale",      1.0)])[0]
    zero_point = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
    return (tensor.astype(np.float32) - zero_point) * scale

# --- Motion Detection ---

def has_motion_baseline(delta):
    score = float(np.sum(cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]))
    return score > 8000

def has_motion_optimized(delta):
    # cv2.countNonZero is faster than np.sum on binary images
    # score > 8000 (where pixels are 0 or 255) is equivalent to
    # countNonZero > 8000 / 255 (~31.37)
    score_nonzero = cv2.countNonZero(cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1])
    return score_nonzero > 31

# --- YOLOX Post-processing ---

def process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels):
    boxes_dq  = dequantize(boxes_raw,  boxes_q)[0]
    scores_dq = dequantize(scores_raw, scores_q)[0]
    class_ids = class_idx_raw[0].astype(np.int32)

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
        if xmax <= xmin or ymax <= ymin: continue
        bw = xmax - xmin
        bh = ymax - ymin
        cx_n = xmin + bw / 2
        direction = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
        if bh > 0.5:   proximity = "very close"
        elif bh > 0.3: proximity = "close"
        elif bh > 0.15:proximity = "near"
        else:           proximity = "far"
        detections.append({
            "label": label, "direction": direction, "proximity": proximity,
            "confidence": round(score, 3), "box": [round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)],
        })
    return detections

def process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels):
    # Filter in quantized domain
    s_scale = scores_q.get("scales", [scores_q.get("scale", 1.0)])[0]
    s_zp = scores_q.get("zero_points", [scores_q.get("zero_point", 0)])[0]

    # score = (raw - zp) * scale >= 0.45  => raw >= 0.45 / scale + zp
    q_threshold = int(np.ceil(0.45 / s_scale + s_zp))

    # scores_raw is [1, 8400]
    indices = np.where(scores_raw[0] >= q_threshold)[0]

    if len(indices) == 0:
        return []

    # Dequantize only filtered
    filtered_scores_raw = scores_raw[0][indices]
    filtered_boxes_raw = boxes_raw[0][indices]
    filtered_class_raw = class_idx_raw[0][indices]

    scores_dq = (filtered_scores_raw.astype(np.float32) - s_zp) * s_scale

    b_scale = boxes_q.get("scales", [boxes_q.get("scale", 1.0)])[0]
    b_zp = boxes_q.get("zero_points", [boxes_q.get("zero_point", 0)])[0]
    boxes_dq = (filtered_boxes_raw.astype(np.float32) - b_zp) * b_scale

    class_ids = filtered_class_raw.astype(np.int32)

    # Convert to list for faster iteration
    scores_list = scores_dq.tolist()
    boxes_list = boxes_dq.tolist()
    class_list = class_ids.tolist()

    detections = []
    for i in range(len(scores_list)):
        score = scores_list[i]
        cid = class_list[i]
        label = labels[cid] if cid < len(labels) else "unknown"
        cx, cy, w, h = boxes_list[i]
        xmin = max(0.0, (cx - w / 2) / 640.0)
        xmax = min(1.0, (cx + w / 2) / 640.0)
        ymin = max(0.0, (cy - h / 2) / 640.0)
        ymax = min(1.0, (cy + h / 2) / 640.0)
        if xmax <= xmin or ymax <= ymin: continue
        bw = xmax - xmin
        bh = ymax - ymin
        cx_n = xmin + bw / 2
        direction = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
        if bh > 0.5:   proximity = "very close"
        elif bh > 0.3: proximity = "close"
        elif bh > 0.15:proximity = "near"
        else:           proximity = "far"
        detections.append({
            "label": label, "direction": direction, "proximity": proximity,
            "confidence": round(score, 3), "box": [round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)],
        })
    return detections

def run_benchmarks():
    print("--- Benchmark: Motion Detection ---")
    delta = np.zeros((480, 640), dtype=np.uint8)
    cv2.rectangle(delta, (100, 100), (110, 110), 255, -1) # ~100 pixels

    assert has_motion_baseline(delta) == has_motion_optimized(delta)

    start = time.time()
    for _ in range(1000): has_motion_baseline(delta)
    print(f"Baseline (1000 runs): {time.time() - start:.4f}s")

    start = time.time()
    for _ in range(1000): has_motion_optimized(delta)
    print(f"Optimized (1000 runs): {time.time() - start:.4f}s")

    print("\n--- Benchmark: YOLOX Post-processing ---")
    boxes_raw = np.random.randint(0, 255, (1, 8400, 4), dtype=np.uint8)
    scores_raw = np.random.randint(0, 255, (1, 8400), dtype=np.uint8)
    # Ensure some detections pass the threshold
    scores_raw[0, :10] = 200
    class_idx_raw = np.random.randint(0, 80, (1, 8400), dtype=np.uint8)

    boxes_q = {"scale": 4.415665626525879, "zero_point": 51}
    scores_q = {"scale": 0.0038128476589918137, "zero_point": 0}
    labels = [f"label_{i}" for i in range(80)]

    res_baseline = process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)
    res_optimized = process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)

    assert res_baseline == res_optimized
    print("Functional parity verified!")

    start = time.time()
    for _ in range(100): process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)
    print(f"Baseline (100 runs): {time.time() - start:.4f}s")

    start = time.time()
    for _ in range(100): process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q, labels)
    print(f"Optimized (100 runs): {time.time() - start:.4f}s")

if __name__ == "__main__":
    run_benchmarks()
