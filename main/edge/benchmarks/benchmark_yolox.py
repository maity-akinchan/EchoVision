import numpy as np
import time

def dequantize(tensor, qp: dict) -> np.ndarray:
    scale      = qp.get("scales",      [qp.get("scale",      1.0)])[0]
    zero_point = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
    return (tensor.astype(np.float32) - zero_point) * scale

def process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q):
    boxes_dq  = dequantize(boxes_raw,  boxes_q)[0]   # [8400, 4]
    scores_dq = dequantize(scores_raw, scores_q)[0]  # [8400]
    class_ids = class_idx_raw[0].astype(np.int32)          # [8400]

    detections = []
    for i in range(len(scores_dq)):
        score = float(scores_dq[i])
        if score < 0.45:
            continue

        cid = int(class_ids[i])
        cx, cy, w, h = boxes_dq[i]
        detections.append((cid, score, cx, cy, w, h))
    return detections

def process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q):
    s_scale = scores_q.get("scales", [scores_q.get("scale", 1.0)])[0]
    s_zero  = scores_q.get("zero_points", [scores_q.get("zero_point", 0)])[0]
    raw_threshold = int(np.ceil(0.45 / s_scale + s_zero))

    indices = np.where(scores_raw[0] >= raw_threshold)[0]
    if indices.size == 0:
        return []

    boxes_dq  = dequantize(boxes_raw[0][indices], boxes_q)
    scores_dq = dequantize(scores_raw[0][indices], scores_q)
    class_ids = class_idx_raw[0][indices].astype(np.int32)

    boxes_list = boxes_dq.tolist()
    scores_list = scores_dq.tolist()
    class_list = class_ids.tolist()

    detections = []
    for i in range(len(scores_list)):
        score = scores_list[i]
        cid = class_list[i]
        cx, cy, w, h = boxes_list[i]
        detections.append((cid, score, cx, cy, w, h))
    return detections

def benchmark():
    boxes_raw = np.random.randint(0, 256, (1, 8400, 4), dtype=np.uint8)
    scores_raw = np.random.randint(0, 256, (1, 8400), dtype=np.uint8)
    class_idx_raw = np.random.randint(0, 80, (1, 8400), dtype=np.uint8)

    boxes_q = {"scale": 4.415665626525879, "zero_point": 51}
    scores_q = {"scale": 0.0038128476589918137, "zero_point": 0}

    # Warmup
    for _ in range(10):
        process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q)
        process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q)

    iterations = 1000

    start = time.time()
    for _ in range(iterations):
        process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q)
    end = time.time()
    print(f"Baseline: {(end - start) / iterations * 1000:.4f} ms per call")

    start = time.time()
    for _ in range(iterations):
        process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q)
    end = time.time()
    print(f"Optimized: {(end - start) / iterations * 1000:.4f} ms per call")

    # Verify correctness
    res_b = process_yolox_baseline(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q)
    res_o = process_yolox_optimized(boxes_raw, scores_raw, class_idx_raw, boxes_q, scores_q)

    print(f"Correctness match: {len(res_b) == len(res_o)}")
    if len(res_b) == len(res_o) and len(res_b) > 0:
        match = True
        for b, o in zip(res_b, res_o):
            if b[0] != o[0] or abs(b[1] - o[1]) > 1e-5:
                match = False
                break
        print(f"Values match: {match}")

if __name__ == "__main__":
    benchmark()
