package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

private const val TAG = "AndroidInferenceEngine"

/**
 * AndroidInferenceEngine — On-device YOLO object detection for live mode.
 * Runs when edge inference is disabled or in live stream mode.
 * Uses YOLO Lite model for real-time detection on Android.
 */
class AndroidInferenceEngine(private val context: Context) {

    private var yoloInterpreter: Interpreter? = null
    private val labels = mutableListOf<String>()
    private val INPUT_SIZE = 640  // yolox uses 640x640
    private val CONF_THRESHOLD = 0.45f

    init {
        loadYoloModel()
    }

    private fun loadYoloModel() {
        try {
            val modelBuffer = FileUtil.loadMappedFile(context, "yolox.tflite")
            val options = Interpreter.Options()
            try {
                // Bolt: Enable GPU acceleration if supported
                options.addDelegate(GpuDelegate())
                Log.i(TAG, "GPU delegate enabled for YOLO model")
            } catch (e: Exception) {
                Log.w(TAG, "GPU delegate failed, falling back to CPU: ${e.message}")
            }
            yoloInterpreter = Interpreter(modelBuffer, options)
            loadLabels()
            Log.i(TAG, "YOLO model loaded successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load YOLO model: ${e.message}")
        }
    }

    private fun loadLabels() {
        try {
            val labelText = context.assets.open("yolox_labels.txt").bufferedReader().readText()
            labels.clear()
            labels.addAll(labelText.split("\n").filter { it.isNotBlank() })
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load labels: ${e.message}")
            // Fallback COCO labels
            labels.addAll(listOf(
                "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck",
                "boat", "traffic light", "fire hydrant", "stop sign", "parking meter", "bench",
                "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra",
                "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
                "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove",
                "skateboard", "surfboard", "tennis racket", "bottle", "wine glass", "cup",
                "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
                "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
                "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
                "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
                "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
                "toothbrush"
            ))
        }
    }

    /**
     * Run YOLO detection on a bitmap frame.
     * Returns list of detections with label, confidence, and bounding box.
     */
    fun detectObjects(bitmap: Bitmap): List<Detection> {
        val interpreter = yoloInterpreter ?: return emptyList()

        val resized = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, false)
        val inputBuffer = bitmapToByteBuffer(resized)
        resized.recycle()

        // YOLOX output: boxes [1,8400,4] uint8, scores [1,8400] uint8, class_idx [1,8400] uint8
        val boxesArray = Array(1) { Array(8400) { ByteArray(4) } }
        val scoresArray = Array(1) { ByteArray(8400) }
        val classArray = Array(1) { ByteArray(8400) }
        
        val outputs = mapOf(
            0 to boxesArray,
            1 to scoresArray,
            2 to classArray
        )
        
        try {
            interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)
        } catch (e: Exception) {
            Log.e(TAG, "Inference failed: ${e.message}")
            return emptyList()
        }

        return postprocessYolo(boxesArray[0], scoresArray[0], classArray[0], bitmap.width, bitmap.height)
    }

    private fun bitmapToByteBuffer(bitmap: Bitmap): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(1 * INPUT_SIZE * INPUT_SIZE * 3)
        buffer.order(ByteOrder.nativeOrder())
        
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        
        // YOLOX expects uint8 [0-255]
        for (pixel in pixels) {
            buffer.put(((pixel shr 16 and 0xFF)).toByte())
            buffer.put(((pixel shr 8 and 0xFF)).toByte())
            buffer.put(((pixel and 0xFF)).toByte())
        }
        
        return buffer
    }

    private fun postprocessYolo(
        boxes: Array<ByteArray>,
        scores: ByteArray,
        classes: ByteArray,
        imgWidth: Int,
        imgHeight: Int
    ): List<Detection> {
        val detections = mutableListOf<Detection>()
        
        // Dequantize using metadata params: boxes scale=4.416, zero=51; scores scale=0.00381, zero=0
        val boxScale = 4.416f
        val boxZero = 51
        val scoreScale = 0.00381f
        
        // Bolt: Pre-calculate quantized threshold for faster filtering
        // 0.45 / 0.00381 = 118.11 -> 119
        val scoreThresholdQuantized = 119

        for (i in 0 until 8400) {
            val scoreRaw = scores[i].toInt() and 0xFF
            if (scoreRaw < scoreThresholdQuantized) continue

            val score = scoreRaw * scoreScale
            
            val cx = ((boxes[i][0].toInt() and 0xFF) - boxZero) * boxScale
            val cy = ((boxes[i][1].toInt() and 0xFF) - boxZero) * boxScale
            val w = ((boxes[i][2].toInt() and 0xFF) - boxZero) * boxScale
            val h = ((boxes[i][3].toInt() and 0xFF) - boxZero) * boxScale
            
            val xmin = ((cx - w / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            val ymin = ((cy - h / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            val xmax = ((cx + w / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            val ymax = ((cy + h / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            
            if (xmax <= xmin || ymax <= ymin) continue
            
            val classIdx = classes[i].toInt() and 0xFF
            val label = if (classIdx < labels.size) labels[classIdx] else "object"
            val bh = ymax - ymin
            val cxNorm = xmin + (xmax - xmin) / 2
            val direction = when {
                cxNorm < 0.33f -> "left"
                cxNorm > 0.67f -> "right"
                else -> "center"
            }
            val proximity = when {
                bh > 0.5f -> "very close"
                bh > 0.3f -> "close"
                bh > 0.15f -> "near"
                else -> "far"
            }
            
            detections.add(Detection(
                label = label,
                confidence = score,
                box = floatArrayOf(ymin, xmin, ymax, xmax),
                direction = direction,
                proximity = proximity
            ))
        }
        
        return detections.sortedByDescending { it.confidence }.take(10)
    }

    fun shutdown() {
        yoloInterpreter?.close()
    }

    data class Detection(
        val label: String,
        val confidence: Float,
        val box: FloatArray,
        val direction: String,
        val proximity: String
    )
}
