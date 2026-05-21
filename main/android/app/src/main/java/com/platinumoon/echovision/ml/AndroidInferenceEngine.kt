package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

private const val TAG = "AndroidInferenceEngine"

/**
 * AndroidInferenceEngine — On-device YOLO object detection for live mode.
 * Runs when edge inference is disabled or in live stream mode.
 * Uses the selected YOLO/YOLOX model from assets for real-time detection on Android.
 */
class AndroidInferenceEngine(
    private val context: Context,
    private val modelName: String = "yolox"
) {

    private var yoloInterpreter: Interpreter? = null
    private val labels = mutableListOf<String>()
    private val INPUT_SIZE = 640
    private val CONF_THRESHOLD = 0.40f

    // Whether this is a modern YOLOv8/v11/v26 float32 model
    private var isModernYolo = false

    init {
        isModernYolo = modelName.contains("yolov8") || modelName.contains("yolo11") || modelName.contains("yolo26")
        loadYoloModel()
    }

    private fun loadYoloModel() {
        try {
            val filename = "${modelName}.tflite"
            val modelBuffer = FileUtil.loadMappedFile(context, filename)
            yoloInterpreter = Interpreter(modelBuffer)
            loadLabels()
            Log.i(TAG, "YOLO model loaded successfully: $filename (ModernYolo=$isModernYolo)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load YOLO model $modelName: ${e.message}")
            // Fallback to yolox if custom model fails to load
            if (modelName != "yolox") {
                try {
                    val modelBuffer = FileUtil.loadMappedFile(context, "yolox.tflite")
                    yoloInterpreter = Interpreter(modelBuffer)
                    isModernYolo = false
                    loadLabels()
                    Log.i(TAG, "Fallback YOLO model (yolox.tflite) loaded successfully")
                } catch (ex: Exception) {
                    Log.e(TAG, "Fallback YOLO model also failed: ${ex.message}")
                }
            }
        }
    }

    private fun loadLabels() {
        try {
            val labelFilename = if (modelName == "yolov8n_float32") "yolox_labels.txt" else "${modelName}_labels.txt"
            val labelText = try {
                context.assets.open(labelFilename).bufferedReader().readText()
            } catch (ex: Exception) {
                // Fallback to yolox labels
                context.assets.open("yolox_labels.txt").bufferedReader().readText()
            }
            labels.clear()
            labels.addAll(labelText.split("\n").filter { it.isNotBlank() })
            Log.d(TAG, "Loaded ${labels.size} labels for $modelName")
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

        if (isModernYolo) {
            // Modern YOLOv8/v11/v26 float32 output: [1, 84, 8400] float32 tensor
            val outputArray = Array(1) { Array(84) { FloatArray(8400) } }
            try {
                interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), mapOf(0 to outputArray))
                return postprocessModernYolo(outputArray[0], bitmap.width, bitmap.height)
            } catch (e: Exception) {
                Log.e(TAG, "Modern YOLO inference failed: ${e.message}")
                return emptyList()
            }
        } else {
            // Classic YOLOX quantized: boxes [1,8400,4] uint8, scores [1,8400] uint8, class_idx [1,8400] uint8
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
                return postprocessYolo(boxesArray[0], scoresArray[0], classArray[0], bitmap.width, bitmap.height)
            } catch (e: Exception) {
                Log.e(TAG, "YOLOX inference failed: ${e.message}")
                return emptyList()
            }
        }
    }

    private fun bitmapToByteBuffer(bitmap: Bitmap): ByteBuffer {
        val bytesPerChannel = if (isModernYolo) 4 else 1
        val buffer = ByteBuffer.allocateDirect(1 * INPUT_SIZE * INPUT_SIZE * 3 * bytesPerChannel)
        buffer.order(ByteOrder.nativeOrder())
        
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        
        for (pixel in pixels) {
            val r = (pixel shr 16 and 0xFF)
            val g = (pixel shr 8 and 0xFF)
            val b = (pixel and 0xFF)
            
            if (isModernYolo) {
                // Normalize float32 [0.0 - 1.0] for float models
                buffer.putFloat(r / 255.0f)
                buffer.putFloat(g / 255.0f)
                buffer.putFloat(b / 255.0f)
            } else {
                // uint8 [0-255] for quantized models
                buffer.put(r.toByte())
                buffer.put(g.toByte())
                buffer.put(b.toByte())
            }
        }
        
        return buffer
    }

    private fun postprocessModernYolo(
        output: Array<FloatArray>,
        imgWidth: Int,
        imgHeight: Int
    ): List<Detection> {
        val detections = mutableListOf<Detection>()
        
        // Output format: [84, 8400]
        // Rows 0-3: [cx, cy, w, h] of bounding boxes
        // Rows 4-83: Class probabilities for COCO 80 classes
        for (i in 0 until 8400) {
            var maxScore = 0.0f
            var classIdx = -1
            
            for (c in 4 until 84) {
                val score = output[c][i]
                if (score > maxScore) {
                    maxScore = score
                    classIdx = c - 4
                }
            }
            
            if (maxScore < CONF_THRESHOLD) continue
            
            val cx = output[0][i]
            val cy = output[1][i]
            val w = output[2][i]
            val h = output[3][i]
            
            val xmin = ((cx - w / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            val ymin = ((cy - h / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            val xmax = ((cx + w / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            val ymax = ((cy + h / 2) / INPUT_SIZE).coerceIn(0f, 1f)
            
            if (xmax <= xmin || ymax <= ymin) continue
            
            val label = if (classIdx >= 0 && classIdx < labels.size) labels[classIdx] else "object"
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
                confidence = maxScore,
                box = floatArrayOf(ymin, xmin, ymax, xmax),
                direction = direction,
                proximity = proximity
            ))
        }
        
        return detections.sortedByDescending { it.confidence }.take(10)
    }

    private fun postprocessYolo(
        boxes: Array<ByteArray>,
        scores: ByteArray,
        classes: ByteArray,
        imgWidth: Int,
        imgHeight: Int
    ): List<Detection> {
        val detections = mutableListOf<Detection>()
        
        val boxScale = 4.416f
        val boxZero = 51
        val scoreScale = 0.00381f
        
        for (i in 0 until 8400) {
            val score = (scores[i].toInt() and 0xFF) * scoreScale
            if (score < CONF_THRESHOLD) continue
            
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
