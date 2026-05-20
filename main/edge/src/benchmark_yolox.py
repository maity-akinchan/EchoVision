import numpy as np
import time
import sys
import os
import json

# Define the optimized post-processing function exactly as in inference.py
def _postprocess_optimized(boxes_r, scores_r, cls_r, labels, output_details):
    """Optimized YOLOX post-processing: filter in quantized domain first."""
    # 1. Calculate quantized threshold (0.45)
    sqp = output_details[1]["quantization_parameters"]
    s_scale = sqp.get("scales", [sqp.get("scale", 1.0)])[0]
    s_zero  = sqp.get("zero_points", [sqp.get("zero_point", 0)])[0]
    q_thresh = int(np.ceil(0.45 / s_scale + s_zero))

    # 2. Filter in quantized domain using NumPy boolean indexing
    valid_mask = scores_r[0] >= q_thresh
    indices = np.where(valid_mask)[0]

    if len(indices) == 0:
        return []

    # 3. Only dequantize what we need
    scores_q = scores_r[0][indices]
    scores = (scores_q.astype(np.float32) - s_zero) * s_scale

    bqp = output_details[0]["quantization_parameters"]
    b_scale = bqp.get("scales", [bqp.get("scale", 1.0)])[0]
    b_zero  = bqp.get("zero_points", [bqp.get("zero_point", 0)])[0]

    boxes_q = boxes_r[0][indices]
    boxes = (boxes_q.astype(np.float32) - b_zero) * b_scale

    cls = cls_r[0][indices].astype(np.int32)

    out = []
    # Optimization: Converting to lists before iteration is faster for small detection sets
    scores_list = scores.tolist()
    boxes_list = boxes.tolist()
    cls_list = cls.tolist()

    for i in range(len(scores_list)):
        sc = scores_list[i]
        # Final check with float threshold to handle rounding precision
        if sc < 0.45: continue
        cid = cls_list[i]
        label = labels[cid] if cid < len(labels) else "unknown"
        cx, cy, w, h = boxes_list[i]
        xmin = max(0.0, (cx - w/2) / 640.0)
        xmax = min(1.0, (cx + w/2) / 640.0)
        ymin = max(0.0, (cy - h/2) / 640.0)
        ymax = min(1.0, (cy + h/2) / 640.0)
        if xmax <= xmin or ymax <= ymin: continue
        bh = ymax - ymin; cx_n = xmin + (xmax - xmin) / 2
        dir_ = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
        prox = "very close" if bh > 0.5 else ("close" if bh > 0.3 else ("near" if bh > 0.15 else "far"))
        out.append(dict(label=label, direction=dir_, proximity=prox,
                        confidence=round(sc, 3),
                        box=[round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)]))
    return out

def deq_original(tensor, qp):
    s = qp.get("scales", [qp.get("scale", 1.0)])[0]
    z = qp.get("zero_points", [qp.get("zero_point", 0)])[0]
    return (tensor.astype(np.float32) - z) * s

def postprocess_original(boxes_r, scores_r, cls_r, labels, output_details):
    boxes  = deq_original(boxes_r,  output_details[0]["quantization_parameters"])[0]
    scores = deq_original(scores_r, output_details[1]["quantization_parameters"])[0]
    cls    = cls_r[0].astype(np.int32)
    out = []
    for i in range(len(scores)):
        sc = float(scores[i])
        if sc < 0.45: continue
        cid = int(cls[i])
        label = labels[cid] if cid < len(labels) else "unknown"
        cx, cy, w, h = boxes[i]
        xmin = max(0.0, (cx - w/2) / 640.0)
        xmax = min(1.0, (cx + w/2) / 640.0)
        ymin = max(0.0, (cy - h/2) / 640.0)
        ymax = min(1.0, (cy + h/2) / 640.0)
        if xmax <= xmin or ymax <= ymin: continue
        bh = ymax - ymin; cx_n = xmin + (xmax - xmin) / 2
        dir_ = "left" if cx_n < 0.33 else ("right" if cx_n > 0.67 else "center")
        prox = "very close" if bh > 0.5 else ("close" if bh > 0.3 else ("near" if bh > 0.15 else "far"))
        out.append(dict(label=label, direction=dir_, proximity=prox,
                        confidence=round(sc, 3),
                        box=[round(ymin,3), round(xmin,3), round(ymax,3), round(xmax,3)]))
    return out

# Mock data
labels = ["person"] * 80
output_details = [
    {"quantization_parameters": {"scale": 4.415665626525879, "zero_point": 51}},
    {"quantization_parameters": {"scale": 0.0038128476589918137, "zero_point": 0}},
]

# 8400 detections, most are low confidence
scores_r = np.zeros((1, 8400), dtype=np.uint8)
scores_r[0, 100] = 120 # Above threshold (119)
scores_r[0, 200] = 200 # Above threshold
boxes_r = np.random.randint(0, 255, (1, 8400, 4), dtype=np.uint8)
cls_r = np.zeros((1, 8400), dtype=np.uint8)

# Verify correctness
res_orig = postprocess_original(boxes_r, scores_r, cls_r, labels, output_details)
res_opt = _postprocess_optimized(boxes_r, scores_r, cls_r, labels, output_details)

assert res_orig == res_opt
print("Correctness verified!")

# Benchmark
iters = 1000
t0 = time.time()
for _ in range(iters):
    postprocess_original(boxes_r, scores_r, cls_r, labels, output_details)
t1 = time.time()
print(f"Original: {(t1-t0)/iters*1000:.4f} ms per call")

t0 = time.time()
for _ in range(iters):
    _postprocess_optimized(boxes_r, scores_r, cls_r, labels, output_details)
t1 = time.time()
print(f"Optimized: {(t1-t0)/iters*1000:.4f} ms per call")
