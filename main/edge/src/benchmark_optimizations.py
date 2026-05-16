import numpy as np
import time

# Mocking the dequantize function from main.py
def dequantize(tensor, qp: dict) -> np.ndarray:
    scale      = qp.get("scales",      [qp.get("scale",      1.0)])[0]
    zero_point = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
    return (tensor.astype(np.float32) - zero_point) * scale

# Baseline implementation from main.py
def process_yolox_outputs_baseline(boxes_raw, scores_raw, class_idx_raw, labels, output_details):
    boxes_q  = output_details[0]["quantization_parameters"]
    scores_q = output_details[1]["quantization_parameters"]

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

# Optimized implementation
def process_yolox_outputs_optimized(boxes_raw, scores_raw, class_idx_raw, labels, output_details):
    boxes_q  = output_details[0]["quantization_parameters"]
    scores_q = output_details[1]["quantization_parameters"]

    # Calculate quantized threshold
    s_scale = scores_q.get("scales", [scores_q.get("scale", 1.0)])[0]
    s_zero  = scores_q.get("zero_points", [scores_q.get("zero_point", 0)])[0]
    q_threshold = int(np.ceil(0.45 / s_scale + s_zero))

    # Masking in quantized domain
    mask = scores_raw[0] >= q_threshold
    if not np.any(mask):
        return []

    # Apply mask to all raw arrays
    scores_filt_raw = scores_raw[0][mask]
    boxes_filt_raw = boxes_raw[0][mask]
    class_idx_filt_raw = class_idx_raw[0][mask]

    # Dequantize only filtered results
    scores_dq = dequantize(scores_filt_raw, scores_q)
    boxes_dq = dequantize(boxes_filt_raw, boxes_q)
    class_ids = class_idx_filt_raw.astype(np.int32)

    # Convert to lists for faster iteration
    scores_list = scores_dq.tolist()
    boxes_list = boxes_dq.tolist()
    class_ids_list = class_ids.tolist()

    detections = []
    for i in range(len(scores_list)):
        score = scores_list[i]
        # Redundant check because of float dequantization, but good for safety
        if score < 0.45:
            continue

        cid = class_ids_list[i]
        label = labels[cid] if cid < len(labels) else "unknown"

        cx, cy, w, h = boxes_list[i]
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

def main():
    # Setup mock data
    labels = ["person"] * 80
    output_details = [
        {"quantization_parameters": {"scale": 4.415665626525879, "zero_point": 51}}, # boxes
        {"quantization_parameters": {"scale": 0.0038128476589918137, "zero_point": 0}}, # scores
        {} # class_idx
    ]

    np.random.seed(42)
    boxes_raw = np.random.randint(0, 255, (1, 8400, 4), dtype=np.uint8)
    scores_raw = np.random.randint(0, 255, (1, 8400), dtype=np.uint8)
    class_idx_raw = np.random.randint(0, 80, (1, 8400), dtype=np.uint8)

    # Ensure some detections pass the threshold
    scores_raw[0, :10] = 200 # Well above 119

    # Correctness check
    baseline_res = process_yolox_outputs_baseline(boxes_raw, scores_raw, class_idx_raw, labels, output_details)
    optimized_res = process_yolox_outputs_optimized(boxes_raw, scores_raw, class_idx_raw, labels, output_details)

    assert len(baseline_res) == len(optimized_res), f"Length mismatch: {len(baseline_res)} vs {len(optimized_res)}"
    for i in range(len(baseline_res)):
        assert baseline_res[i] == optimized_res[i], f"Mismatch at index {i}:\n{baseline_res[i]}\n{optimized_res[i]}"

    print("Correctness check passed!")

    # Benchmark
    iters = 100

    start = time.time()
    for _ in range(iters):
        process_yolox_outputs_baseline(boxes_raw, scores_raw, class_idx_raw, labels, output_details)
    baseline_time = (time.time() - start) / iters

    start = time.time()
    for _ in range(iters):
        process_yolox_outputs_optimized(boxes_raw, scores_raw, class_idx_raw, labels, output_details)
    optimized_time = (time.time() - start) / iters

    print(f"Baseline time:  {baseline_time*1000:.4f} ms")
    print(f"Optimized time: {optimized_time*1000:.4f} ms")
    print(f"Speedup:        {baseline_time/optimized_time:.2f}x")

if __name__ == "__main__":
    main()
