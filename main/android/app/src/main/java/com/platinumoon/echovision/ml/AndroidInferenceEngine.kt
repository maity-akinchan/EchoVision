package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import org.tensorflow.lite.DataType
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp

private const val TAG = "AndroidInferenceEngine"

/**
 * AndroidInferenceEngine — Dynamic On-device Inference Engine.
 * Dynamically analyzes input/output shapes to identify and execute inference for:
 * 1. Classifiers (e.g. MobileNetV3, DenseNet121)
 * 2. Modern YOLOs (e.g. YOLO11n, YOLO26n)
 * 3. General Detectors (e.g. YOLOX, GearGuard, RF-DETR)
 */
class AndroidInferenceEngine(
    private val context: Context,
    private val modelName: String = "yolox"
) {

    private var yoloInterpreter: Interpreter? = null
    private val labels = mutableListOf<String>()
    private val CONF_THRESHOLD = 0.40f

    // Dynamic model shapes & properties
    private var inputWidth = 640
    private var inputHeight = 640
    private var isFloatInput = true

    private var isClassifier = false
    private var isModernYolo = false
    private var isGeneralDetector = false

    init {
        loadYoloModel()
    }

    private fun loadYoloModel() {
        try {
            val filename = "${modelName}.tflite"
            val modelBuffer = FileUtil.loadMappedFile(context, filename)
            yoloInterpreter = Interpreter(modelBuffer)
            analyzeInterpreter()
            loadLabels()
            Log.i(
                TAG,
                "Model loaded successfully: $filename (width=$inputWidth, height=$inputHeight, isFloat=$isFloatInput, " +
                "classifier=$isClassifier, modernYolo=$isModernYolo, generalDetector=$isGeneralDetector)"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load model $modelName: ${e.message}")
            shutdown()
            // Fallback to yolox if custom model fails to load
            if (modelName != "yolox") {
                try {
                    val modelBuffer = FileUtil.loadMappedFile(context, "yolox.tflite")
                    yoloInterpreter = Interpreter(modelBuffer)
                    analyzeInterpreter()
                    loadLabels("yolox")
                    Log.i(TAG, "Fallback YOLO model (yolox.tflite) loaded successfully")
                } catch (ex: Exception) {
                    shutdown()
                    Log.e(TAG, "Fallback YOLO model also failed: ${ex.message}")
                }
            }
        }
    }

    private fun analyzeInterpreter() {
        val interpreter = yoloInterpreter ?: return

        // 1. Analyze input tensor
        val inputTensor = interpreter.getInputTensor(0)
        val inputShape = inputTensor.shape()
        // Standard input shape: [batch, height, width, channels]
        require(inputShape.size == 4 && inputShape[0] == 1 && inputShape[3] == 3)
        require(inputTensor.dataType() in setOf(DataType.FLOAT32, DataType.UINT8))
        run {
            inputHeight = inputShape[1]
            inputWidth = inputShape[2]
        }
        isFloatInput = inputTensor.dataType() == DataType.FLOAT32

        // 2. Analyze output tensors to determine model category
        val outputCount = interpreter.outputTensorCount
        isClassifier = false
        isModernYolo = false
        isGeneralDetector = false

        if (outputCount == 1) {
            val shape = interpreter.getOutputTensor(0).shape()
            if (shape != null) {
                if (shape.size == 2) {
                    isClassifier = true
                } else if (shape.size == 3) {
                    require(interpreter.getOutputTensor(0).dataType() == DataType.FLOAT32)
                    require(shape[0] == 1 && shape[1] in 5..1024 && shape[2] > 0)
                    isModernYolo = true
                }
            }
        } else if (outputCount >= 3) {
            isGeneralDetector = true
        }
        require(isClassifier || isModernYolo || isGeneralDetector) { "Unsupported output tensors" }
    }

    private fun loadLabels(modelName: String = this.modelName) {
        try {
            val labelFilename = if (modelName == "yolov8n_float32") "yolox_labels.txt" else "${modelName}_labels.txt"
            val labelText = try {
                context.assets.open(labelFilename).bufferedReader().readText()
            } catch (ex: Exception) {
                shutdown()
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
     * Run dynamic detection/classification on a bitmap frame.
     * Returns list of detections with label, confidence, bounding box, direction, and proximity.
     */
    @Synchronized
    fun detectObjects(bitmap: Bitmap): List<Detection> {
        val interpreter = yoloInterpreter ?: return emptyList()

        val resized = Bitmap.createScaledBitmap(bitmap, inputWidth, inputHeight, false)
        val inputBuffer = bitmapToByteBuffer(resized)
        if (resized !== bitmap) resized.recycle()

        return when {
            isClassifier -> {
                val tensor = interpreter.getOutputTensor(0)
                val shape = tensor.shape() ?: return emptyList()
                val numClasses = shape[1]
                val isFloat = tensor.dataType() == DataType.FLOAT32

                val outputBuffer = ByteBuffer.allocateDirect(1 * numClasses * (if (isFloat) 4 else 1))
                    .order(ByteOrder.nativeOrder())

                try {
                    interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), mapOf(0 to outputBuffer))
                    postprocessClassifier(outputBuffer, numClasses, isFloat, tensor.quantizationParams())
                } catch (e: Exception) {
                    Log.e(TAG, "Classifier inference failed: ${e.message}")
                    emptyList()
                }
            }
            isModernYolo -> {
                val tensor = interpreter.getOutputTensor(0)
                val shape = tensor.shape() ?: return emptyList()
                val numFeatures = shape[1]
                val numPredictions = shape[2]

                // Standard modern float YOLO expects multidimensional float array outputs:
                val outputArray = Array(1) { Array(numFeatures) { FloatArray(numPredictions) } }
                try {
                    interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), mapOf(0 to outputArray))
                    postprocessModernYolo(outputArray[0], numFeatures, numPredictions)
                } catch (e: Exception) {
                    Log.e(TAG, "Modern YOLO inference failed: ${e.message}")
                    emptyList()
                }
            }
            isGeneralDetector -> {
                val tensor0 = interpreter.getOutputTensor(0)
                val tensor1 = interpreter.getOutputTensor(1)
                val tensor2 = interpreter.getOutputTensor(2)

                val numDetections = tensor0.shape()?.get(1) ?: return emptyList()

                val isFloat0 = tensor0.dataType() == DataType.FLOAT32
                val isFloat1 = tensor1.dataType() == DataType.FLOAT32
                val isFloat2 = tensor2.dataType() == DataType.FLOAT32

                val boxesBuffer = ByteBuffer.allocateDirect(1 * numDetections * 4 * (if (isFloat0) 4 else 1)).order(ByteOrder.nativeOrder())
                val scoresBuffer = ByteBuffer.allocateDirect(1 * numDetections * (if (isFloat1) 4 else 1)).order(ByteOrder.nativeOrder())
                val classBuffer = ByteBuffer.allocateDirect(1 * numDetections * (if (isFloat2) 4 else 1)).order(ByteOrder.nativeOrder())

                val outputs = mapOf(0 to boxesBuffer, 1 to scoresBuffer, 2 to classBuffer)
                try {
                    interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputs)
                    postprocessGeneralDetector(
                        boxesBuffer, scoresBuffer, classBuffer,
                        numDetections,
                        isFloat0, isFloat1, isFloat2,
                        tensor0.quantizationParams(),
                        tensor1.quantizationParams(),
                        tensor2.quantizationParams()
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "General Detector inference failed: ${e.message}")
                    emptyList()
                }
            }
            else -> emptyList()
        }
    }

    private fun bitmapToByteBuffer(bitmap: Bitmap): ByteBuffer {
        val bytesPerChannel = if (isFloatInput) 4 else 1
        val buffer = ByteBuffer.allocateDirect(1 * inputWidth * inputHeight * 3 * bytesPerChannel)
        buffer.order(ByteOrder.nativeOrder())

        val pixels = IntArray(inputWidth * inputHeight)
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

        for (pixel in pixels) {
            val r = (pixel shr 16 and 0xFF)
            val g = (pixel shr 8 and 0xFF)
            val b = (pixel and 0xFF)

            if (isFloatInput) {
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

    private fun postprocessClassifier(
        outputBuffer: ByteBuffer,
        numClasses: Int,
        isFloat: Boolean,
        qp: Tensor.QuantizationParams?
    ): List<Detection> {
        outputBuffer.rewind()

        val scale = qp?.getScale() ?: 1.0f
        val zeroPoint = qp?.getZeroPoint() ?: 0

        val scores = FloatArray(numClasses)
        for (i in 0 until numClasses) {
            scores[i] = if (isFloat) {
                outputBuffer.float
            } else {
                ((outputBuffer.get().toInt() and 0xFF) - zeroPoint) * scale
            }
        }

        // Softmax normalization
        val maxVal = scores.maxOrNull() ?: 0.0f
        val expScores = DoubleArray(numClasses)
        var sumExp = 0.0
        for (i in 0 until numClasses) {
            val e = exp(scores[i] - maxVal).toDouble()
            expScores[i] = e
            sumExp += e
        }
        val probs = FloatArray(numClasses)
        for (i in 0 until numClasses) {
            probs[i] = (expScores[i] / sumExp).toFloat()
        }

        // Find top 3
        val indexedList = probs.mapIndexed { index, value -> Pair(index, value) }
        val top3 = indexedList.sortedByDescending { it.second }.take(3)

        val detections = mutableListOf<Detection>()
        for (pair in top3) {
            val classIdx = pair.first
            val score = pair.second
            if (score < 0.05f) continue
            val label = if (classIdx >= 0 && classIdx < labels.size) labels[classIdx] else "class_$classIdx"

            detections.add(Detection(
                label = label,
                confidence = score,
                box = floatArrayOf(0.0f, 0.0f, 1.0f, 1.0f),
                direction = "center",
                proximity = "near"
            ))
        }
        return detections
    }

    private fun postprocessModernYolo(
        output: Array<FloatArray>,
        numFeatures: Int,
        numPredictions: Int
    ): List<Detection> {
        val detections = mutableListOf<Detection>()

        for (i in 0 until numPredictions) {
            var maxScore = 0.0f
            var classIdx = -1

            for (c in 4 until numFeatures) {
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

            val (xmin, ymin, xmax, ymax) = detectionBox(cx, cy, w, h, inputWidth, inputHeight) ?: continue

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

        return nms(detections).take(10)
    }

    private fun postprocessGeneralDetector(
        boxesBuffer: ByteBuffer,
        scoresBuffer: ByteBuffer,
        classBuffer: ByteBuffer,
        numDetections: Int,
        isFloat0: Boolean,
        isFloat1: Boolean,
        isFloat2: Boolean,
        qp0: Tensor.QuantizationParams?,
        qp1: Tensor.QuantizationParams?,
        qp2: Tensor.QuantizationParams?
    ): List<Detection> {
        boxesBuffer.rewind()
        scoresBuffer.rewind()
        classBuffer.rewind()

        val scale0 = qp0?.getScale() ?: 1.0f
        val zeroPoint0 = qp0?.getZeroPoint() ?: 0

        val scale1 = qp1?.getScale() ?: 1.0f
        val zeroPoint1 = qp1?.getZeroPoint() ?: 0

        val scale2 = qp2?.getScale() ?: 1.0f
        val zeroPoint2 = qp2?.getZeroPoint() ?: 0

        val detections = mutableListOf<Detection>()

        for (i in 0 until numDetections) {
            val score = if (isFloat1) {
                scoresBuffer.float
            } else {
                ((scoresBuffer.get().toInt() and 0xFF) - zeroPoint1) * scale1
            }

            val rawCx = if (isFloat0) boxesBuffer.float else ((boxesBuffer.get().toInt() and 0xFF) - zeroPoint0) * scale0
            val rawCy = if (isFloat0) boxesBuffer.float else ((boxesBuffer.get().toInt() and 0xFF) - zeroPoint0) * scale0
            val rawW = if (isFloat0) boxesBuffer.float else ((boxesBuffer.get().toInt() and 0xFF) - zeroPoint0) * scale0
            val rawH = if (isFloat0) boxesBuffer.float else ((boxesBuffer.get().toInt() and 0xFF) - zeroPoint0) * scale0

            val classIdx = if (isFloat2) {
                classBuffer.float.toInt()
            } else {
                classBuffer.get().toInt() and 0xFF
            }

            if (score < CONF_THRESHOLD) continue

            // Determine if coordinates are scaled to pixel space or normalized
            val isPixelSpace = (rawCx > 1.0f || rawCy > 1.0f || rawW > 1.0f || rawH > 1.0f)

            val cx = if (isPixelSpace) rawCx / inputWidth else rawCx
            val cy = if (isPixelSpace) rawCy / inputHeight else rawCy
            val w = if (isPixelSpace) rawW / inputWidth else rawW
            val h = if (isPixelSpace) rawH / inputHeight else rawH

            val xmin = (cx - w / 2).coerceIn(0f, 1f)
            val ymin = (cy - h / 2).coerceIn(0f, 1f)
            val xmax = (cx + w / 2).coerceIn(0f, 1f)
            val ymax = (cy + h / 2).coerceIn(0f, 1f)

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
                confidence = score,
                box = floatArrayOf(ymin, xmin, ymax, xmax),
                direction = direction,
                proximity = proximity
            ))
        }

        return nms(detections).take(10)
    }

    private fun boxIoU(a: FloatArray, b: FloatArray): Float {
        val yminA = a[0]; val xminA = a[1]; val ymaxA = a[2]; val xmaxA = a[3]
        val yminB = b[0]; val xminB = b[1]; val ymaxB = b[2]; val xmaxB = b[3]

        val intersectionYmin = maxOf(yminA, yminB)
        val intersectionXmin = maxOf(xminA, xminB)
        val intersectionYmax = minOf(ymaxA, ymaxB)
        val intersectionXmax = minOf(xmaxA, xmaxB)

        val intersectionHeight = maxOf(0f, intersectionYmax - intersectionYmin)
        val intersectionWidth = maxOf(0f, intersectionXmax - intersectionXmin)
        val intersectionArea = intersectionHeight * intersectionWidth

        val areaA = (ymaxA - yminA) * (xmaxA - xminA)
        val areaB = (ymaxB - yminB) * (xmaxB - xminB)
        val unionArea = areaA + areaB - intersectionArea

        if (unionArea <= 0f) return 0f
        return intersectionArea / unionArea
    }

    private fun nms(detections: List<Detection>, iouThreshold: Float = 0.45f): List<Detection> {
        val sorted = detections.sortedByDescending { it.confidence }
        val result = mutableListOf<Detection>()
        val visited = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (visited[i]) continue
            val d1 = sorted[i]
            result.add(d1)
            visited[i] = true
            for (j in i + 1 until sorted.size) {
                if (visited[j]) continue
                val d2 = sorted[j]
                if (d1.label == d2.label) {
                    val iou = boxIoU(d1.box, d2.box)
                    if (iou > iouThreshold) {
                        visited[j] = true
                    }
                }
            }
        }
        return result
    }

    @Synchronized
    fun shutdown() {
        yoloInterpreter?.close()
        yoloInterpreter = null
    }

    data class Detection(
        val label: String,
        val confidence: Float,
        val box: FloatArray,
        val direction: String,
        val proximity: String
    )
}
