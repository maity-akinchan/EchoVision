package com.platinumoon.echovision.ml

/** TFLite exports can use either fractions or model input pixels. */
internal fun detectionBox(cx: Float, cy: Float, w: Float, h: Float, width: Int, height: Int): FloatArray? {
    if (!cx.isFinite() || !cy.isFinite() || !w.isFinite() || !h.isFinite() ||
        w <= 0 || h <= 0 || width <= 0 || height <= 0) return null
    val pixels = maxOf(cx, cy, w, h) > 1.0f
    val dx = if (pixels) width.toFloat() else 1f
    val dy = if (pixels) height.toFloat() else 1f
    val left = ((cx - w / 2) / dx).coerceIn(0f, 1f)
    val top = ((cy - h / 2) / dy).coerceIn(0f, 1f)
    val right = ((cx + w / 2) / dx).coerceIn(0f, 1f)
    val bottom = ((cy + h / 2) / dy).coerceIn(0f, 1f)
    if (right <= left || bottom <= top) return null
    return floatArrayOf(left, top, right, bottom)
}
