import time
import numpy as np
import cv2

def dequantize(tensor, qp: dict) -> np.ndarray:
    scale      = qp.get("scales",      [qp.get("scale",      1.0)])[0]
    zero_point = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
    return (tensor.astype(np.float32) - zero_point) * scale

# --- Motion Detection Benchmark ---

def has_motion_baseline(frame, prev_frame):
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
    gray = cv2.GaussianBlur(gray, (21, 21), 0)
    if prev_frame is None:
        return True, gray
    delta = cv2.absdiff(prev_frame, gray)
    score = float(np.sum(cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]))
    return score > 8000, gray

def has_motion_optimized(frame, prev_frame):
    gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
    gray = cv2.GaussianBlur(gray, (21, 21), 0)
    if prev_frame is None:
        return True, gray
    delta = cv2.absdiff(prev_frame, gray)
    # Optimization: use cv2.countNonZero instead of np.sum
    # score > 8000 is equivalent to countNonZero > 31 because 8000 / 255 = 31.37
    motion = cv2.countNonZero(cv2.threshold(delta, 25, 255, cv2.THRESH_BINARY)[1]) > 31
    return motion, gray

def benchmark_motion():
    print("--- Motion Detection Benchmark ---")
    frame = np.random.randint(0, 256, (480, 640, 3), dtype=np.uint8)
    prev_frame = np.random.randint(0, 256, (480, 640), dtype=np.uint8)

    # Warmup
    has_motion_baseline(frame, prev_frame)
    has_motion_optimized(frame, prev_frame)

    iters = 100

    start = time.time()
    for _ in range(iters):
        res_b, _ = has_motion_baseline(frame, prev_frame)
    end = time.time()
    baseline_time = (end - start) / iters
    print(f"Baseline: {baseline_time*1000:.4f} ms")

    start = time.time()
    for _ in range(iters):
        res_o, _ = has_motion_optimized(frame, prev_frame)
    end = time.time()
    optimized_time = (end - start) / iters
    print(f"Optimized: {optimized_time*1000:.4f} ms")
    print(f"Speedup: {baseline_time / optimized_time:.2f}x")

    # Correctness check (not strictly identical due to floating point if we used float, but here it's int)
    # Actually 8000 / 255 = 31.37, so > 31 means >= 32. 32 * 255 = 8160.
    # np.sum of thresholded image (0 or 255) will be N * 255.
    # N * 255 > 8000 => N > 8000/255 => N > 31.37 => N >= 32.
    # countNonZero > 31 => N >= 32. Matches!

    assert res_b == res_o, f"Result mismatch: baseline={res_b}, optimized={res_o}"
    print("Correctness verified.")

# --- YOLOX Output Benchmark ---

def process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q):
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

def process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q):
    # Optimization: Filter in quantized domain
    s_scale = scores_q.get("scales", [scores_q.get("scale", 1.0)])[0]
    s_zp = scores_q.get("zero_points", [scores_q.get("zero_point", 0)])[0]

    # score = (raw - zp) * scale >= 0.45  => raw >= 0.45 / scale + zp
    score_threshold_q = int(np.ceil(0.45 / s_scale + s_zp))

    scores_raw_flat = scores_raw[0]
    mask = scores_raw_flat >= score_threshold_q

    if not np.any(mask):
        return []

    # Filter before dequantize
    scores_filt_q = scores_raw_flat[mask]
    boxes_filt_q = boxes_raw[0][mask]
    class_ids_filt = class_idx_raw[0][mask].astype(np.int32)

    # Dequantize only filtered
    scores_dq = (scores_filt_q.astype(np.float32) - s_zp) * s_scale

    b_scale = boxes_q.get("scales", [boxes_q.get("scale", 1.0)])[0]
    b_zp = boxes_q.get("zero_points", [boxes_q.get("zero_point", 0)])[0]
    boxes_dq = (boxes_filt_q.astype(np.float32) - b_zp) * b_scale

    # Convert to list for faster iteration if many detections,
    # but here we use it as per memory suggestion.
    scores_dq_list = scores_dq.tolist()
    boxes_dq_list = boxes_dq.tolist()
    class_ids_list = class_ids_filt.tolist()

    detections = []
    for i in range(len(scores_dq_list)):
        score = scores_dq_list[i]
        cid = class_ids_list[i]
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

def benchmark_yolox():
    print("\n--- YOLOX Post-processing Benchmark ---")
    labels = [f"label_{i}" for i in range(80)]
    boxes_q = {"scale": 4.415665626525879, "zero_point": 51}
    scores_q = {"scale": 0.0038128476589918137, "zero_point": 0}

    # 8400 anchor points
    boxes_raw = np.random.randint(0, 256, (1, 8400, 4), dtype=np.uint8)
    scores_raw = np.random.randint(0, 256, (1, 8400), dtype=np.uint8)
    # ensure some detections pass
    scores_raw[0, :10] = 200
    class_idx_raw = np.random.randint(0, 80, (1, 8400), dtype=np.uint8)

    # Warmup
    process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)
    process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)

    iters = 100

    start = time.time()
    for _ in range(iters):
        res_b = process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)
    end = time.time()
    baseline_time = (end - start) / iters
    print(f"Baseline: {baseline_time*1000:.4f} ms")

    start = time.time()
    for _ in range(iters):
        res_o = process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, labels, boxes_q, scores_q)
    end = time.time()
    optimized_time = (end - start) / iters
    print(f"Optimized: {optimized_time*1000:.4f} ms")
    print(f"Speedup: {baseline_time / optimized_time:.2f}x")

    assert res_b == res_o, "Result mismatch!"
    print("Correctness verified.")

if __name__ == "__main__":
    benchmark_motion()
    benchmark_yolox()
