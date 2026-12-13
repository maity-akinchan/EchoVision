package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.platinumoon.echovision.data.EnvironmentContextRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.suspendCoroutine
import kotlin.coroutines.resume
import kotlin.math.abs

private const val TAG = "OcrProcessor"

/**
 * OcrProcessor — Production-grade Text Recognition v2 using Google ML Kit.
 *
 * Implements [MLKitProcessor] for the extensible pipeline.
 *
 * ## Capabilities
 * - **Multi-script**: Latin (English) + Devanagari (Hindi) recognition
 * - **Structured output**: Preserves TextBlock → Line → Element → Symbol hierarchy
 * - **Text classification**: Identifies text type (sign, document, label, etc.)
 * - **Natural reading order**: Sorts blocks top→bottom, left→right
 * - **Deduplication**: Won't re-announce text within a configurable window
 * - **Confidence filtering**: Filters low-confidence text blocks
 * - **TTS-friendly**: Generates clean spoken output for blind users
 *
 * ## Sources
 * - `pi_p2p`: Frames from Pi camera via TCP bridge (triggered by edge or manual)
 * - `android_camera`: Live camera frames from Android device
 * - `document_scanner`: High-res document images from ML Kit Document Scanner
 * - `auto_ocr`: Auto-triggered OCR from edge text detection
 */
object OcrProcessor : MLKitProcessor {

    override val id = "ocr"
    override val displayName = "Text Recognition"

    // ── Recognizers ──────────────────────────────────────────────────────────

    private var latinRecognizer: TextRecognizer? = null
    private var devanagariRecognizer: TextRecognizer? = null

    /** Which script to use for the current session. */
    enum class Script { LATIN, DEVANAGARI, AUTO }

    var activeScript: Script = Script.LATIN
        private set

    // ── State ────────────────────────────────────────────────────────────────

    private val _latestResult = MutableStateFlow<OcrResult?>(null)
    val latestResult: StateFlow<OcrResult?> = _latestResult.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    /** History of recent OCR results for deduplication and context. */
    private const val MAX_HISTORY = 20
    private val recognitionLock = Mutex()
    private val recentResults = ArrayDeque<OcrResult>(MAX_HISTORY)

    /** Callback for TTS announcement of OCR results. */
    var onTextDetected: ((String) -> Unit)? = null

    // ── Configuration ────────────────────────────────────────────────────────

    /** Minimum confidence for a text block to be included (0.0–1.0). */
    var minBlockConfidence: Float = 0.4f

    /** Seconds within which identical text won't be re-announced. */
    var deduplicationWindowSec: Int = 15

    /** Maximum characters to read aloud in a single announcement. */
    var maxTtsLength: Int = 300



    // ── MLKitProcessor Implementation ────────────────────────────────────────

    override fun init(context: Context) = ensureRecognizers()

    @Synchronized
    private fun ensureRecognizers() {
        if (latinRecognizer != null && devanagariRecognizer != null) return
        latinRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        devanagariRecognizer = TextRecognition.getClient(
            DevanagariTextRecognizerOptions.Builder().build()
        )
        Log.i(TAG, "Text Recognition v2 initialized (Latin + Devanagari)")
    }

    override fun acceptsSource(source: String): Boolean =
        source in setOf("pi_p2p", "android_camera", "document_scanner", "auto_ocr", "unified_pipeline")

    override suspend fun process(bitmap: Bitmap, source: String): ProcessorResult? {
        val result = recognizeText(bitmap, source)
        return if (result != null && result.fullText.isNotBlank()) {
            OcrProcessorResult(result, source)
        } else null
    }

    override fun close() {
        latinRecognizer?.close()
        devanagariRecognizer?.close()
        latinRecognizer = null
        devanagariRecognizer = null
    }

    // ── Public API ───────────────────────────────────────────────────────────

    /**
     * Set the active script for OCR recognition.
     * AUTO will try Latin first, then Devanagari if Latin yields no results.
     */
    fun setScript(script: Script) {
        activeScript = script
        Log.i(TAG, "Script set to: $script")
    }

    /**
     * Process an image for text recognition. This is the main entry point.
     *
     * @param bitmap The image to process
     * @param source Where the image came from (for logging/dedup)
     * @return Structured OCR result, or null if no text found
     */
    suspend fun recognizeText(bitmap: Bitmap, source: String = "unknown"): OcrResult? {
        return recognitionLock.withLock { recognizeSerially(bitmap, source) }
    }

    private suspend fun recognizeSerially(bitmap: Bitmap, source: String): OcrResult? {
        _isProcessing.value = true
        var temporary: Bitmap? = null
        try {
            ensureRecognizers()
            val processedBitmap = preprocessForOcr(bitmap)
            if (processedBitmap !== bitmap) temporary = processedBitmap
            val inputImage = InputImage.fromBitmap(processedBitmap, 0)

            val visionText = when (activeScript) {
                Script.LATIN -> recognizeWith(latinRecognizer!!, inputImage)
                Script.DEVANAGARI -> recognizeWith(devanagariRecognizer!!, inputImage)
                Script.AUTO -> {
                    // Try Latin first; if no results, try Devanagari
                    val latin = recognizeWith(latinRecognizer!!, inputImage)
                    if (latin != null && latin.text.isNotBlank()) {
                        latin
                    } else {
                        recognizeWith(devanagariRecognizer!!, inputImage)
                    }
                }
            }

            if (visionText == null || visionText.text.isBlank()) return null
            val result = buildOcrResult(visionText, source, processedBitmap.width, processedBitmap.height)
            if (result.fullText.isBlank()) return null

            // Deduplication check
            if (isDuplicate(result)) {
                Log.d(TAG, "Duplicate text detected, skipping announcement")
                _isProcessing.value = false
                return result // Still return the result, just don't announce
            }

            // Store and announce
            _latestResult.value = result
            addToHistory(result)
            EnvironmentContextRepository.addOcrEvent(result.fullText)

            // TTS announcement
            val speech = buildTtsSpeech(result)
            if (source != "document_scanner" && speech.isNotBlank()) {
                onTextDetected?.invoke(speech)
            }

            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "OCR processing error: ${e.message}", e)
            return null
        } finally {
            temporary?.recycle()
            _isProcessing.value = false
        }
    }

    /**
     * Pre-process a bitmap for better OCR accuracy:
     * • Upscale if the image is narrower than 1200 px (2× scaling improves small-text detection)
     * • Enhance contrast using CLAHE-like equalisation on the luminance channel
     *
     * Returns the original bitmap unchanged if no pre-processing is needed,
     * or a NEW bitmap that the caller must recycle after use.
     */
    private fun preprocessForOcr(bitmap: Bitmap): Bitmap {
        val targetWidth = 1600
        val scaleFactor = if (bitmap.width < targetWidth) {
            minOf(2f, targetWidth.toFloat() / bitmap.width, 3072f / bitmap.height)
        } else {
            1.0f
        }

        return if (scaleFactor > 1.05f) {
            val newW = (bitmap.width * scaleFactor).toInt()
            val newH = (bitmap.height * scaleFactor).toInt()
            Log.d(TAG, "OCR pre-process: upscaling ${bitmap.width}×${bitmap.height} → ${newW}×${newH} (×${".1f".format(scaleFactor)})")
            Bitmap.createScaledBitmap(bitmap, newW, newH, true)
        } else {
            bitmap  // No copy needed
        }
    }

    /**
     * Process a Bitmap received from the Pi via P2P bridge.
     * Legacy entry point preserved for backward compatibility with PiConnectionManager.
     */
    suspend fun processImageFromPi(bitmap: Bitmap): String? {
        val result = recognizeText(bitmap, "pi_p2p")
        return result?.fullText
    }

    // ── Internal Recognition ─────────────────────────────────────────────────

    private suspend fun recognizeWith(
        recognizer: TextRecognizer,
        image: InputImage
    ): Text? = suspendCoroutine { cont ->
        recognizer.process(image)
            .addOnCanceledListener { cont.resume(null) }
            .addOnSuccessListener { text -> cont.resume(text) }
            .addOnFailureListener { e ->
                Log.e(TAG, "Recognition failed: ${e.message}")
                cont.resume(null)
            }
    }

    // ── Result Building ──────────────────────────────────────────────────────

    private fun buildOcrResult(
        visionText: Text,
        source: String,
        imageWidth: Int,
        imageHeight: Int
    ): OcrResult {
        val blocks = visionText.textBlocks
            .mapNotNull { block -> buildTextBlock(block, imageWidth, imageHeight) }
            .sortedWith(READING_ORDER_COMPARATOR)

        val fullText = blocks.joinToString("\n") { it.text }
        val textType = classifyTextType(blocks, imageWidth, imageHeight)
        val avgConfidence = if (blocks.isNotEmpty()) {
            blocks.map { it.confidence }.average().toFloat()
        } else 0f

        val detectedScript = if (blocks.any { it.text.any { c -> c.code in 0x0900..0x097F } }) {
            "devanagari"
        } else {
            "latin"
        }

        return OcrResult(
            fullText = fullText,
            textBlocks = blocks,
            textType = textType,
            confidence = avgConfidence,
            detectedScript = detectedScript,
            source = source,
            imageWidth = imageWidth,
            imageHeight = imageHeight
        )
    }

    private fun buildTextBlock(
        block: Text.TextBlock,
        imageWidth: Int,
        imageHeight: Int
    ): OcrTextBlock? {
        // Skip blocks below confidence threshold
        // ML Kit v2 doesn't always provide confidence at block level,
        // so we compute average from lines
        val lines = block.lines.mapIndexed { idx, line ->
            OcrLine(
                text = line.text,
                boundingBox = line.boundingBox,
                confidence = line.confidence ?: 0.8f,
                lineIndex = idx,
                elements = line.elements.map { elem ->
                    OcrElement(
                        text = elem.text,
                        boundingBox = elem.boundingBox,
                        confidence = elem.confidence ?: 0.8f
                    )
                }
            )
        }

        val avgConf = if (lines.isNotEmpty()) {
            lines.map { it.confidence }.average().toFloat()
        } else 0f

        if (avgConf < minBlockConfidence) return null

        return OcrTextBlock(
            text = block.text,
            boundingBox = block.boundingBox,
            confidence = avgConf,
            lines = lines,
            recognizedLanguage = block.recognizedLanguage ?: "und"
        )
    }

    // ── Text Classification ──────────────────────────────────────────────────

    /**
     * Classify detected text into a category based on layout analysis.
     */
    private fun classifyTextType(
        blocks: List<OcrTextBlock>,
        imageWidth: Int,
        imageHeight: Int
    ): TextType {
        if (blocks.isEmpty()) return TextType.UNKNOWN

        val totalBlocks = blocks.size
        val avgBlockArea = blocks.mapNotNull { it.boundingBox }.map {
            (it.width().toFloat() / imageWidth) * (it.height().toFloat() / imageHeight)
        }.average()

        val totalChars = blocks.sumOf { it.text.length }
        val maxLines = blocks.maxOf { it.lines.size }

        return when {
            // Sign: 1-2 short blocks, large text relative to image, usually centered
            totalBlocks <= 3 && totalChars < 50 && avgBlockArea > 0.05 -> TextType.SIGN

            // Document: Many blocks, many lines, structured layout
            totalBlocks >= 3 && maxLines >= 3 && totalChars > 100 -> TextType.DOCUMENT

            // Label: Small text, usually a single block, small area
            totalBlocks == 1 && totalChars < 30 && avgBlockArea < 0.03 -> TextType.LABEL

            // Screen: Bright area with structured text (heuristic)
            totalBlocks >= 2 && totalChars > 50 && avgBlockArea > 0.02 -> TextType.SCREEN

            else -> TextType.UNKNOWN
        }
    }

    // ── Deduplication ────────────────────────────────────────────────────────

    private fun isDuplicate(result: OcrResult): Boolean {
        val now = System.currentTimeMillis()
        val windowMs = deduplicationWindowSec * 1000L

        return recentResults.any { prev ->
            (now - prev.timestamp < windowMs) && textSimilarity(prev.fullText, result.fullText) > 0.75f
        }
    }

    /**
     * Simple Jaccard similarity between two text strings (word-level).
     */
    private fun textSimilarity(a: String, b: String): Float {
        val wordsA = a.lowercase().split(Regex("\\s+")).toSet()
        val wordsB = b.lowercase().split(Regex("\\s+")).toSet()
        if (wordsA.isEmpty() && wordsB.isEmpty()) return 1f
        val union = (wordsA + wordsB).size.toFloat()
        val intersection = wordsA.intersect(wordsB).size.toFloat()
        return intersection / union
    }

    private fun addToHistory(result: OcrResult) {
        if (recentResults.size >= MAX_HISTORY) recentResults.removeFirst()
        recentResults.addLast(result)
    }

    // ── TTS Speech Building ──────────────────────────────────────────────────

    /**
     * Build natural-language TTS output from OCR result.
     * Adapts based on text type for optimal blind-user experience.
     */
    private fun buildTtsSpeech(result: OcrResult): String {
        if (result.fullText.isBlank()) return ""

        val prefix = when (result.textType) {
            TextType.SIGN -> "Sign reads: "
            TextType.DOCUMENT -> "Document text: "
            TextType.LABEL -> "Label says: "
            TextType.SCREEN -> "Screen shows: "
            TextType.UNKNOWN -> "Text detected: "
        }

        val text = result.fullText.take(maxTtsLength)

        // For documents, read first few lines then summarize
        if (result.textType == TextType.DOCUMENT && result.textBlocks.size > 3) {
            val firstLines = result.textBlocks
                .take(3)
                .joinToString(". ") { it.text.take(80) }
            val remaining = result.textBlocks.size - 3
            return "${prefix}${firstLines}. And $remaining more sections."
        }

        return "$prefix$text"
    }

    // ── Reading Order ────────────────────────────────────────────────────────

    /**
     * Comparator that sorts text blocks in natural reading order:
     * top-to-bottom, then left-to-right within the same vertical band.
     */
    private val READING_ORDER_COMPARATOR = Comparator<OcrTextBlock> { a, b ->
        val boxA = a.boundingBox ?: return@Comparator 0
        val boxB = b.boundingBox ?: return@Comparator 0

        // If blocks are on roughly the same line (vertical centers within 30% of height)
        val verticalOverlap = abs(boxA.centerY() - boxB.centerY()) <
                (minOf(boxA.height(), boxB.height()) * 0.3)

        if (verticalOverlap) {
            // Same line: sort left to right
            boxA.left - boxB.left
        } else {
            // Different lines: sort top to bottom
            boxA.top - boxB.top
        }
    }

    // ── Recent Results for Context Queries ────────────────────────────────────

    fun getRecentResults(lastSeconds: Int = 60): List<OcrResult> {
        val cutoff = System.currentTimeMillis() - (lastSeconds * 1000L)
        return recentResults.filter { it.timestamp >= cutoff }
    }

    fun clearHistory() {
        recentResults.clear()
        _latestResult.value = null
    }
}

// ═════════════════════════════════════════════════════════════════════════════
// Data Classes
// ═════════════════════════════════════════════════════════════════════════════

/** Top-level OCR result for a single processed image. */
data class OcrResult(
    val fullText: String,
    val textBlocks: List<OcrTextBlock>,
    val textType: TextType,
    val confidence: Float,
    val detectedScript: String,
    val source: String,
    val imageWidth: Int = 0,
    val imageHeight: Int = 0,
    val timestamp: Long = System.currentTimeMillis()
)

/** A rectangular block of text containing one or more lines. */
data class OcrTextBlock(
    val text: String,
    val boundingBox: Rect?,
    val confidence: Float,
    val lines: List<OcrLine>,
    val recognizedLanguage: String = "und"
)

/** A single line of text within a block. */
data class OcrLine(
    val text: String,
    val boundingBox: Rect?,
    val confidence: Float,
    val lineIndex: Int,
    val elements: List<OcrElement> = emptyList()
)

/** A single word or word-like entity within a line. */
data class OcrElement(
    val text: String,
    val boundingBox: Rect?,
    val confidence: Float
)

/** Classification of detected text content. */
enum class TextType(val displayName: String) {
    SIGN("Sign"),
    DOCUMENT("Document"),
    LABEL("Label"),
    SCREEN("Screen"),
    UNKNOWN("Text")
}

/** Pipeline result wrapper for OCR. */
class OcrProcessorResult(
    val ocrResult: OcrResult,
    source: String
) : ProcessorResult("ocr", source = source)
