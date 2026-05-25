package com.platinumoon.echovision.ml

import com.platinumoon.echovision.data.FaceRepository
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.speech.tts.TextToSpeech
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private const val TAG = "FaceRecognitionEngine"

class FaceRecognitionEngine(
    private val context: Context,
    initialLocale: Locale = Locale.US,
    private val onNativeSpeak: ((String) -> Unit)? = null
) : TextToSpeech.OnInitListener {

    private val prefs  = context.getSharedPreferences("registered_faces", Context.MODE_PRIVATE)
    private var tts: TextToSpeech? = null
    private var ttsLocale: Locale  = initialLocale
    private var ttsReady           = false

    private val faceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            // 0.05f = 5% of frame — detects faces at much greater distances than the default 0.15f.
            // Pi crops are already person-bounded so the face fills a reasonable fraction of the image.
            .setMinFaceSize(0.05f)
            .build()
    )

    private var tflite: Interpreter? = null
    private val registeredFaces = java.util.concurrent.ConcurrentHashMap<String, List<FloatArray>>()

    var lastUnrecognizedEmbedding: FloatArray? = null
    var lastUnrecognizedDirection: String = "center"

    /** Room-backed face repository for auto-enrollment. Set by PiConnectionManager. */
    var faceRepository: FaceRepository? = null

    // HIGH-05: Single supervised scope for all coroutines owned by this engine
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val isProcessing = java.util.concurrent.atomic.AtomicBoolean(false)
    private var processingJob: kotlinx.coroutines.Job? = null
    private var lastSpokenIdentity = ""
    private var lastSpokenTime = 0L

    // HIGH-06: similarityThreshold and minFaceSize are mutable so ReinforcementEngine can tune them
    var similarityThreshold: Float = 0.82f
    var minFaceSize: Int = 80
    /** Padding applied to the person bounding-box crop on the Pi side (echoed here for RE). */
    var cropPaddingFactor: Float = 0.15f

    // Reinforcement engine — wired in by PiConnectionManager
    var reinforcementEngine: ReinforcementEngine? = null


    init {
        tts = TextToSpeech(context, this)
        // HIGH-05: load model on engine scope, not a raw untracked Thread
        engineScope.launch(Dispatchers.IO) {
            validateAssetsAndLoadModel()
            loadRegisteredFaces()
        }
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        if (ttsReady) {
            applyTtsLocale(ttsLocale)
        }
    }

    private fun applyTtsLocale(locale: Locale) {
        try {
            val result = tts?.setLanguage(locale)
            if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.w(TAG, "TTS locale $locale not supported — falling back to US English")
                tts?.setLanguage(Locale.US)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply TTS locale", e)
            ttsReady = false
        }
    }

    fun setLanguage(locale: Locale) {
        ttsLocale = locale
        if (ttsReady) applyTtsLocale(locale)
    }

    fun setSpeechRate(rate: Float) {
        try { tts?.setSpeechRate(rate.coerceIn(0.5f, 2.0f)) } catch (e: Exception) { Log.e(TAG, "Failed to set speech rate", e) }
    }
    fun setPitch(pitch: Float) {
        try { tts?.setPitch(pitch.coerceIn(0.5f, 2.0f)) } catch (e: Exception) { Log.e(TAG, "Failed to set pitch", e) }
    }

    // ── Model loading & Validation ────────────────────────────────────────────
    private fun validateAssetsAndLoadModel() {
        val assetName = "facenet.tflite"
        // HIGH-06: Gracefully degrade when the model asset is absent
        // (model is large and may be provisioned out-of-band)
        val assetExists = try {
            context.assets.open(assetName).use { true }
        } catch (e: Exception) {
            Log.w(TAG, "$assetName not found in assets — face recognition disabled. " +
                "Add the model via Git LFS or copy it into app/src/main/assets/.")
            tflite = null
            return   // ← graceful return, no crash
        }
        if (!assetExists) return

        // 2. Load model
        try {
            val buf = FileUtil.loadMappedFile(context, assetName)
            tflite = Interpreter(buf)
            Log.d(TAG, "$assetName loaded successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load $assetName: ${e.message} — face recognition disabled")
            tflite = null   // ← graceful null, no IllegalStateException
        }
    }

    private fun loadRegisteredFaces() {
        val all = prefs.all
        Log.i(TAG, "Loading registered faces from SharedPreferences: ${all.size} entries")
        all.forEach { (name, value) ->
            if (value is String) {
                try {
                    val samples = value.split(";").mapNotNull { sample ->
                        try {
                            val parts = sample.split(",").map { it.toFloat() }.toFloatArray()
                            if (parts.size == 512) parts else null
                        } catch (_: Exception) { null }
                    }
                    if (samples.isNotEmpty()) {
                        registeredFaces[name] = samples
                        Log.i(TAG, "Loaded face: $name (${samples.size} sample(s))")
                    }
                } catch (_: Exception) {}
            }
        }
        Log.i(TAG, "Total registered faces loaded: ${registeredFaces.size}")
    }

    fun registerLastFace(name: String): Boolean {
        val emb = lastUnrecognizedEmbedding ?: return false
        val existing = registeredFaces[name] ?: emptyList()
        val updated = (existing + emb).takeLast(3)
        registeredFaces[name] = updated
        // Use commit() for synchronous write to guarantee persistence across process death
        val saved = prefs.edit().putString(name, updated.joinToString(";") { it.joinToString(",") }).commit()
        Log.i(TAG, "Registered face '$name' (${updated.size} samples) — persisted=$saved")
        return saved
    }

    fun deleteRegisteredFace(name: String) {
        registeredFaces.remove(name)
        prefs.edit().remove(name).commit()
        Log.i(TAG, "Deleted face: $name")
    }

    fun listRegisteredFaces(): List<String> = registeredFaces.keys.toList()

    /** Returns how many samples are stored for a given face. */
    fun getSampleCount(name: String): Int = registeredFaces[name]?.size ?: 0

    // ── Image processing ──────────────────────────────────────────────────────

    /**
     * Called when the image comes from the Pi's person-crop TCP transfer.
     *
     * The Pi has ALREADY confirmed a person is present in this image, so we apply
     * more aggressive strategies than [processImage] to find the face:
     *
     *  Pass 1 — standard MLKit on upper 50% crop (same as processImage)
     *  Pass 2 — 2× upscaled version of the crop fed to MLKit (helps far/small faces)
     *  Pass 3 — blind embedding: embed the top 45% of the image directly as the face
     *            region, bypassing MLKit entirely. Since the Pi crop is person-bounded,
     *            the head is reliably in the upper portion of the image.
     *
     * Each MLKit miss on a Pi crop is recorded in the [ReinforcementEngine] as a
     * `mlkitMiss` so it can observe the miss pattern separately from outright detection
     * misses.
     */
    fun processImageFromPiCrop(bitmap: Bitmap, direction: String = "center") {
        if (isProcessing.getAndSet(true)) {
            bitmap.recycle()
            return
        }

        val processedBitmap = if (bitmap.width < 32 || bitmap.height < 32) {
            Bitmap.createScaledBitmap(bitmap, bitmap.width.coerceAtLeast(32), bitmap.height.coerceAtLeast(32), true)
                .also { if (it !== bitmap) bitmap.recycle() }
        } else bitmap

        processingJob?.cancel()
        processingJob = engineScope.launch {
            var upperPart: Bitmap? = null
            var upscaled: Bitmap? = null
            try {
                val w = processedBitmap.width
                val h = processedBitmap.height

                // ── Pass 1: MLKit on upper 50% ───────────────────────────────────
                val upperH = (h * 0.50).toInt().coerceAtLeast(32)
                var faces: List<com.google.mlkit.vision.face.Face> = emptyList()
                var usedBitmap = processedBitmap

                if (upperH >= 32) {
                    upperPart = Bitmap.createBitmap(processedBitmap, 0, 0, w, upperH.coerceAtMost(h))
                    faces = Tasks.await(faceDetector.process(InputImage.fromBitmap(upperPart, 0)))
                    if (faces.isNotEmpty()) usedBitmap = upperPart
                    Log.d(TAG, "[PiCrop P1] MLKit upper: ${faces.size} face(s)")
                }

                // ── Pass 2: 2× upscale → MLKit (catches far/small faces) ────────────
                if (faces.isEmpty()) {
                    upscaled = Bitmap.createScaledBitmap(processedBitmap, w * 2, h * 2, true)
                    faces = Tasks.await(faceDetector.process(InputImage.fromBitmap(upscaled, 0)))
                    if (faces.isNotEmpty()) usedBitmap = upscaled
                    Log.d(TAG, "[PiCrop P2] MLKit 2× upscale: ${faces.size} face(s)")
                }

                // ── Pass 3: full image MLKit ───────────────────────────────────
                if (faces.isEmpty()) {
                    faces = Tasks.await(faceDetector.process(InputImage.fromBitmap(processedBitmap, 0)))
                    if (faces.isNotEmpty()) usedBitmap = processedBitmap
                    Log.d(TAG, "[PiCrop P3] MLKit full: ${faces.size} face(s)")
                }

                if (faces.isNotEmpty()) {
                    // MLKit succeeded — delegate to shared recognition logic
                    val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
                    val box  = face.boundingBox
                    val currentMin = reinforcementEngine?.minFaceSize ?: minFaceSize
                    if (box.width() < currentMin || box.height() < currentMin) {
                        Log.d(TAG, "[PiCrop] Face too small (${box.width()}x${box.height()}) min=$currentMin")
                        val wr = box.width().toFloat() / usedBitmap.width
                        reinforcementEngine?.recordMiss(wr); reinforcementEngine?.tickStatus()
                        return@launch
                    }
                    val faceCrop = cropBitmap(usedBitmap, box) ?: usedBitmap
                    if (!isFaceQualityOk(faceCrop)) {
                        if (faceCrop !== usedBitmap && faceCrop !== processedBitmap) faceCrop.recycle()
                        Log.d(TAG, "[PiCrop] Face quality check failed")
                        return@launch
                    }
                    val emb = getEmbedding(faceCrop) ?: run {
                        Log.w(TAG, "Model not loaded — skipping embedding")
                        return@launch
                    }
                    val faceWidthRatio = box.width().toFloat() / usedBitmap.width
                    val identity = recognizeFace(emb)
                    reinforcementEngine?.recordDetection(identity != "Unrecognized", faceWidthRatio)
                    reinforcementEngine?.tickStatus()
                    val now = System.currentTimeMillis()
                    if (identity != lastSpokenIdentity || now - lastSpokenTime > 8000L) {
                        if (identity == "Unrecognized") {
                            lastUnrecognizedEmbedding = emb
                            lastUnrecognizedDirection = direction
                            speak("Unrecognized person $direction")
                        } else {
                            speak("Person $identity $direction")
                        }
                        lastSpokenIdentity = identity; lastSpokenTime = now
                    }
                    if (faceCrop !== usedBitmap && faceCrop !== processedBitmap) faceCrop.recycle()
                } else {
                    // ── Pass 4: Blind embedding on top 45% of Pi crop ───────────────
                    // Pi confirmed person is here. Embed the top 45% as the assumed head region.
                    // Skip quality check (we relax it for blind embeddings).
                    reinforcementEngine?.recordMlKitMiss()
                    reinforcementEngine?.tickStatus()
                    Log.i(TAG, "[PiCrop P4] MLKit missed all passes — attempting blind embedding on top 45%")
                    val blindH = (h * 0.45).toInt().coerceAtLeast(32)
                    val blindCrop = Bitmap.createBitmap(processedBitmap, 0, 0, w, blindH.coerceAtMost(h))
                    val emb = getEmbedding(blindCrop)
                    blindCrop.recycle()
                    if (emb == null) {
                        Log.w(TAG, "[PiCrop P4] Model not loaded — blind embedding skipped")
                        return@launch
                    }
                    val identity = recognizeFace(emb)
                    Log.i(TAG, "[PiCrop P4] Blind embedding result: $identity")
                    val now = System.currentTimeMillis()
                    if (identity != lastSpokenIdentity || now - lastSpokenTime > 8000L) {
                        if (identity == "Unrecognized") {
                            lastUnrecognizedEmbedding = emb
                            lastUnrecognizedDirection = direction
                            // Qualify the announcement so user knows confidence is lower
                            speak("Possibly unrecognized person $direction")
                        } else {
                            speak("Person $identity $direction")
                        }
                        lastSpokenIdentity = identity; lastSpokenTime = now
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error in processImageFromPiCrop", e)
            } finally {
                upperPart?.recycle()
                upscaled?.recycle()
                processedBitmap.recycle()
                isProcessing.set(false)
            }
        }
    }

    fun processImage(bitmap: Bitmap, direction: String = "center") {
        if (isProcessing.getAndSet(true)) {
            bitmap.recycle()
            return
        }

        var processedBitmap = bitmap
        if (processedBitmap.width < 32 || processedBitmap.height < 32) {
            val newWidth = processedBitmap.width.coerceAtLeast(32)
            val newHeight = processedBitmap.height.coerceAtLeast(32)
            processedBitmap = Bitmap.createScaledBitmap(processedBitmap, newWidth, newHeight, true)
            if (processedBitmap !== bitmap) {
                bitmap.recycle()
            }
        }

        processingJob?.cancel()
        // HIGH-05: Launch on the single engine-owned scope
        processingJob = engineScope.launch {
            var upperPart: Bitmap? = null
            try {
                // 1. Try to find face in the UPPER part (top 50%)
                val upperH = (processedBitmap.height * 0.5).toInt()
                var faces: List<com.google.mlkit.vision.face.Face> = emptyList()
                var usedBitmap = processedBitmap
                
                if (upperH >= 32) {
                    upperPart = Bitmap.createBitmap(processedBitmap, 0, 0, processedBitmap.width, upperH)
                    val imageUpper = InputImage.fromBitmap(upperPart, 0)
                    faces = Tasks.await(faceDetector.process(imageUpper))
                    Log.i(TAG, "Upper part face detection: found ${faces.size} faces")
                    usedBitmap = upperPart
                }
                
                // 2. Fallback to complete image if not found or upper part too small
                if (faces.isEmpty()) {
                    Log.i(TAG, "No faces in upper part (or too small), trying complete image...")
                    val imageFull = InputImage.fromBitmap(processedBitmap, 0)
                    faces = Tasks.await(faceDetector.process(imageFull))
                    Log.i(TAG, "Complete image face detection: found ${faces.size} faces")
                    usedBitmap = processedBitmap
                }
                
                if (faces.isEmpty()) {
                    // RE: record miss with estimated face width from bitmap dimensions
                    val estimatedWidthRatio = processedBitmap.width.toFloat() / 1280f  // Pi frame ~1280px
                    reinforcementEngine?.recordMiss(estimatedWidthRatio)
                    reinforcementEngine?.tickStatus()
                    lastSpokenIdentity = ""
                    return@launch
                }

                // 3. Pick largest face and check quality
                val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
                val box = face.boundingBox
                val currentMinFaceSize = reinforcementEngine?.minFaceSize ?: minFaceSize
                if (box.width() < currentMinFaceSize || box.height() < currentMinFaceSize) {
                    Log.d(TAG, "Face too small (${box.width()}x${box.height()}) — skipping (minFaceSize=$currentMinFaceSize)")
                    // RE: treat as too-far miss
                    val widthRatio = box.width().toFloat() / processedBitmap.width.toFloat()
                    reinforcementEngine?.recordMiss(widthRatio)
                    reinforcementEngine?.tickStatus()
                    return@launch
                }

                val faceCrop = cropBitmap(usedBitmap, box) ?: usedBitmap
                if (!isFaceQualityOk(faceCrop)) {
                    Log.d(TAG, "Face quality check failed — skipping")
                    if (faceCrop !== usedBitmap && faceCrop !== processedBitmap) faceCrop.recycle()
                    return@launch
                }

                val emb = getEmbedding(faceCrop)
                if (emb == null) {
                    Log.w(TAG, "Face recognition model is not loaded. Copy facenet.tflite to app assets.")
                    return@launch
                }

                // Calculate face width ratio for RE feedback
                val faceWidthRatio = box.width().toFloat() / usedBitmap.width.toFloat()

                val identity = recognizeFace(emb)
                val now = System.currentTimeMillis()

                // RE: record outcome
                reinforcementEngine?.recordDetection(identity != "Unrecognized", faceWidthRatio)
                reinforcementEngine?.tickStatus()

                if (identity != lastSpokenIdentity || now - lastSpokenTime > 8000L) {
                    if (identity == "Unrecognized") {
                        lastUnrecognizedEmbedding = emb
                        lastUnrecognizedDirection = direction
                        speak("Unrecognized person $direction")
                        Log.i(TAG, "Label: Unrecognized person $direction")
                    } else {
                        speak("Person $identity $direction")
                        Log.i(TAG, "Label: Person $identity $direction")
                    }
                    lastSpokenIdentity = identity
                    lastSpokenTime = now
                }

                if (faceCrop !== usedBitmap && faceCrop !== processedBitmap) faceCrop.recycle()
            } catch (e: Exception) {
                Log.e(TAG, "Error in processImage coroutine", e)
            } finally {
                upperPart?.recycle()
                processedBitmap.recycle()
                isProcessing.set(false)
            }
        }
    }

    /** Reject blurry or very dark face crops to avoid bad embeddings. */
    internal fun isFaceQualityOk(bitmap: Bitmap): Boolean {
        val scaled = Bitmap.createScaledBitmap(bitmap, 64, 64, false)
        val pixels = IntArray(64 * 64)
        scaled.getPixels(pixels, 0, 64, 0, 0, 64, 64)
        scaled.recycle()
        var sum = 0.0
        var sumSq = 0.0
        for (px in pixels) {
            val gray = (((px shr 16 and 0xFF) * 0.299) + ((px shr 8 and 0xFF) * 0.587) + ((px and 0xFF) * 0.114))
            sum += gray
            sumSq += gray * gray
        }
        val mean = sum / pixels.size
        val variance = sumSq / pixels.size - mean * mean
        // Reject if too dark (mean < 30) or too blurry (variance < 200)
        return mean >= 30.0 && variance >= 200.0
    }

    private fun speak(text: String) {
        if (onNativeSpeak != null) {
            // MED-06: Pi handles TTS when connected — do NOT also speak locally
            onNativeSpeak.invoke(text)
        } else if (ttsReady) {
            // Standalone fallback: no Pi connection, speak locally
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "FaceRec")
            } catch (e: Exception) {
                Log.e(TAG, "TTS speak failed", e)
                ttsReady = false
            }
        }
    }

    /** Speak OCR-read text aloud. Called from PiConnectionManager when OCR result arrives. */
    fun speakOcr(text: String) {
        if (onNativeSpeak != null) {
            onNativeSpeak.invoke(text)
        }
        if (ttsReady) {
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "OCR")
            } catch (e: Exception) {
                Log.e(TAG, "TTS speakOcr failed", e)
            }
        }
    }

    /** Speak only on Android (e.g. for events triggered by the Pi). */
    fun speakLocal(text: String) {
        if (ttsReady) {
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "Local")
            } catch (e: Exception) {
                Log.e(TAG, "TTS speakLocal failed", e)
            }
        }
    }

    internal fun cropBitmap(src: Bitmap, rect: Rect): Bitmap? = try {
        val x = rect.left.coerceAtLeast(0)
        val y = rect.top.coerceAtLeast(0)
        val w = rect.width().coerceAtMost(src.width - x)
        val h = rect.height().coerceAtMost(src.height - y)
        if (w > 0 && h > 0) Bitmap.createBitmap(src, x, y, w, h) else null
    } catch (e: Exception) { null }

    internal fun getEmbedding(bitmap: Bitmap): FloatArray? {
        val tfl = tflite ?: return null
        
        val scaled = Bitmap.createScaledBitmap(bitmap, 160, 160, false)
        val pixels = IntArray(160 * 160)
        scaled.getPixels(pixels, 0, 160, 0, 0, 160, 160)
        scaled.recycle()

        val buf = ByteBuffer.allocateDirect(1 * 160 * 160 * 3 * 4).apply {
            order(ByteOrder.nativeOrder())
            var p = 0
            for (i in 0 until 160) for (j in 0 until 160) {
                val v = pixels[p++]
                putFloat(((v shr 16 and 0xFF) - 127.5f) / 128f)
                putFloat(((v shr 8  and 0xFF) - 127.5f) / 128f)
                putFloat(((v        and 0xFF) - 127.5f) / 128f)
            }
        }
        val out = Array(1) { FloatArray(512) }
        tfl.run(buf, out)
        return normalize(out[0])
    }

    private fun normalize(v: FloatArray): FloatArray {
        val norm = sqrt(v.fold(0f) { s, x -> s + x * x })
        if (norm > 0f) for (i in v.indices) v[i] /= norm
        return v
    }

    private fun recognizeFace(emb: FloatArray): String {
        val threshold = reinforcementEngine?.similarityThreshold ?: similarityThreshold
        var best = "Unrecognized"
        var maxSim = -1f
        registeredFaces.forEach { (name, samples) ->
            // Average similarity across all registered samples for this person
            val avgSim = samples
                .filter { it.size == emb.size }
                .map { cosineSimilarity(emb, it) }
                .average().toFloat()
            if (avgSim > maxSim && avgSim > threshold) {
                maxSim = avgSim
                best = name
            }
        }
        return best
    }

    /** Apply parameters pushed by [ReinforcementEngine]. */
    fun applyReinforcedParams(re: ReinforcementEngine) {
        similarityThreshold = re.similarityThreshold
        minFaceSize = re.minFaceSize
        cropPaddingFactor = re.cropPaddingFactor
        Log.i(TAG, "Applied RE params: sim=%.2f minFace=${minFaceSize}px pad=%.2f".format(
            similarityThreshold, cropPaddingFactor))
    }

    fun resetSceneState() {
        lastSpokenIdentity = ""
        lastSpokenTime = 0L
        processingJob?.cancel()
        Log.i(TAG, "Scene reset: cancelled pending face recognition")
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { dot += a[i]*b[i]; na += a[i]*a[i]; nb += b[i]*b[i] }
        return if (na == 0f || nb == 0f) 0f else dot / (sqrt(na) * sqrt(nb))
    }

    fun shutdown() {
        // HIGH-05: Cancel ALL coroutines owned by this engine
        engineScope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        try { tts?.stop() } catch (e: Exception) {}
        try { tts?.shutdown() } catch (e: Exception) {}
        tflite?.close()
        faceDetector.close()
    }

    // ── Unified Pipeline API ──────────────────────────────────────────────────

    /**
     * Process a bitmap for the unified pipeline.
     * Returns a [FaceResult] instead of speaking directly.
     * TTS is owned by [UnifiedFrameProcessor] / [GeminiProcessor].
     */
    suspend fun processForUnifiedPipeline(
        bitmap: Bitmap,
        frameType: String = "full_frame",
        direction: String = "center"
    ): FaceResult? {
        val tfl = tflite ?: return null

        try {
            val w = bitmap.width
            val h = bitmap.height

            // Pass 1: MLKit on upper 50%
            val upperH = (h * 0.50).toInt().coerceAtLeast(32)
            var faces: List<com.google.mlkit.vision.face.Face> = emptyList()
            var usedBitmap = bitmap
            var upperPart: Bitmap? = null
            var upscaled: Bitmap? = null

            if (upperH >= 32 && upperH <= h) {
                upperPart = Bitmap.createBitmap(bitmap, 0, 0, w, upperH.coerceAtMost(h))
                faces = com.google.android.gms.tasks.Tasks.await(
                    faceDetector.process(com.google.mlkit.vision.common.InputImage.fromBitmap(upperPart, 0))
                )
                if (faces.isNotEmpty()) usedBitmap = upperPart
            }

            // Pass 2: 2× upscale
            if (faces.isEmpty()) {
                upscaled = Bitmap.createScaledBitmap(bitmap, w * 2, h * 2, true)
                faces = com.google.android.gms.tasks.Tasks.await(
                    faceDetector.process(com.google.mlkit.vision.common.InputImage.fromBitmap(upscaled, 0))
                )
                if (faces.isNotEmpty()) usedBitmap = upscaled
            }

            // Pass 3: full image
            if (faces.isEmpty()) {
                faces = com.google.android.gms.tasks.Tasks.await(
                    faceDetector.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bitmap, 0))
                )
                if (faces.isNotEmpty()) usedBitmap = bitmap
            }

            var result: FaceResult? = null

            if (faces.isNotEmpty()) {
                val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }!!
                val box = face.boundingBox
                // If it's a person_crop, it's already tightly cropped from the Pi, so the face might be small relative to the original frame.
                // We shouldn't strictly enforce minFaceSize for person crops, or we can use a very small minimum.
                val currentMin = if (frameType == "person_crop") 20 else (reinforcementEngine?.minFaceSize ?: minFaceSize)
                if (box.width() < currentMin || box.height() < currentMin) {
                    result = null
                } else {
                    val faceCrop = cropBitmap(usedBitmap, box) ?: usedBitmap
                    if (!isFaceQualityOk(faceCrop)) {
                        if (faceCrop !== usedBitmap && faceCrop !== bitmap) faceCrop.recycle()
                        result = null
                    } else {
                        val emb = getEmbedding(faceCrop)
                        if (emb == null) {
                            result = null
                        } else {
                            // Try legacy in-memory faces first
                            val legacyIdentity = recognizeFace(emb)
                            if (legacyIdentity != "Unrecognized") {
                                result = FaceResult(
                                    identity = legacyIdentity,
                                    isRecognized = true,
                                    direction = direction,
                                    confidence = similarityThreshold
                                )
                            } else {
                                // Try Room DB via FaceRepository
                                val repoResult = faceRepository?.recognize(emb)
                                if (repoResult != null) {
                                    result = FaceResult(
                                        identity = repoResult.second,
                                        isRecognized = true,
                                        direction = direction,
                                        faceId = repoResult.first,
                                        confidence = similarityThreshold
                                    )
                                } else {
                                    // Create thumbnail for auto-enrollment
                                    val thumb = Bitmap.createScaledBitmap(faceCrop, 160, 160, true)
                                    lastUnrecognizedEmbedding = emb
                                    lastUnrecognizedDirection = direction
                                    result = FaceResult(
                                        identity = "Unrecognized",
                                        isRecognized = false,
                                        direction = direction,
                                        embedding = emb,
                                        faceBitmap = thumb
                                    )
                                }
                            }
                        }
                        if (faceCrop !== usedBitmap && faceCrop !== bitmap) faceCrop.recycle()
                    }
                }
            } else if (frameType == "person_crop") {
                // Pass 4: Blind embedding on top 45%
                val blindH = (h * 0.45).toInt().coerceAtLeast(32)
                val blindCrop = Bitmap.createBitmap(bitmap, 0, 0, w, blindH.coerceAtMost(h))
                val emb = getEmbedding(blindCrop)
                if (emb == null) {
                    blindCrop.recycle()
                    result = null
                } else {
                    val legacyIdentity = recognizeFace(emb)
                    if (legacyIdentity != "Unrecognized") {
                        result = FaceResult(
                            identity = legacyIdentity,
                            isRecognized = true,
                            direction = direction,
                            confidence = similarityThreshold
                        )
                    } else {
                        val repoResult = faceRepository?.recognize(emb)
                        if (repoResult != null) {
                            result = FaceResult(
                                identity = repoResult.second,
                                isRecognized = true,
                                direction = direction,
                                faceId = repoResult.first,
                                confidence = similarityThreshold
                            )
                        } else {
                            lastUnrecognizedEmbedding = emb
                            lastUnrecognizedDirection = direction
                            result = FaceResult(
                                identity = "Unrecognized",
                                isRecognized = false,
                                direction = direction,
                                embedding = emb,
                                faceBitmap = Bitmap.createScaledBitmap(blindCrop, 160, 160, true)
                            )
                        }
                    }
                    blindCrop.recycle()
                }
            }

            upperPart?.recycle()
            upscaled?.recycle()
            return result

        } catch (e: Exception) {
            Log.e(TAG, "processForUnifiedPipeline error: ${e.message}", e)
            return null
        }
    }
}

// ═════════════════════════════════════════════════════════════════════════════
// Data Classes
// ═════════════════════════════════════════════════════════════════════════════

/**
 * Result from face recognition in the unified pipeline.
 * Returned by [FaceRecognitionEngine.processForUnifiedPipeline].
 */
data class FaceResult(
    val identity: String,
    val isRecognized: Boolean,
    val direction: String,
    val faceId: Long? = null,
    val confidence: Float = 0f,
    val embedding: FloatArray? = null,
    val faceBitmap: Bitmap? = null
)
