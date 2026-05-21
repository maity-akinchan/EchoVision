package com.platinumoon.echovision.ml

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "MLKitPipeline"

/**
 * MLKitPipeline — Extensible processor registry for on-device ML Kit features.
 *
 * Design principles:
 * 1. Each ML Kit feature (OCR, Pose, Doc Scanner, etc.) is a [MLKitProcessor] implementation.
 * 2. Processors register themselves and can be enabled/disabled independently.
 * 3. Frames from the Pi (via P2P) or Android camera are routed to active processors.
 * 4. Results are delivered via processor-specific callbacks and a shared event bus.
 *
 * Future processors can be added by:
 *   1. Implementing [MLKitProcessor]
 *   2. Calling [registerProcessor] during app init
 *   3. No changes to the pipeline core needed.
 */
object MLKitPipeline {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** All registered processors keyed by their unique [MLKitProcessor.id]. */
    private val processors = mutableMapOf<String, MLKitProcessor>()

    /** Active processor IDs (those currently receiving frames). */
    private val _activeProcessors = MutableStateFlow<Set<String>>(emptySet())
    val activeProcessors: StateFlow<Set<String>> = _activeProcessors.asStateFlow()

    /** Latest results from all processors, keyed by processor ID. */
    private val _latestResults = MutableStateFlow<Map<String, ProcessorResult>>(emptyMap())
    val latestResults: StateFlow<Map<String, ProcessorResult>> = _latestResults.asStateFlow()

    // ── Registration ─────────────────────────────────────────────────────────

    /**
     * Register a processor with the pipeline.
     * Safe to call multiple times — duplicate IDs are ignored.
     */
    fun registerProcessor(processor: MLKitProcessor) {
        if (processors.containsKey(processor.id)) {
            Log.d(TAG, "Processor ${processor.id} already registered")
            return
        }
        processors[processor.id] = processor
        Log.i(TAG, "Registered processor: ${processor.id} (${processor.displayName})")
    }

    /** Initialize all registered processors. Call once from Application/Activity. */
    fun initAll(context: Context) {
        processors.values.forEach { proc ->
            try {
                proc.init(context)
                Log.i(TAG, "Initialized ${proc.id}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to init ${proc.id}: ${e.message}")
            }
        }
    }

    // ── Enable / Disable ─────────────────────────────────────────────────────

    fun enableProcessor(id: String) {
        if (processors.containsKey(id)) {
            _activeProcessors.value = _activeProcessors.value + id
            Log.i(TAG, "Enabled processor: $id")
        }
    }

    fun disableProcessor(id: String) {
        _activeProcessors.value = _activeProcessors.value - id
        Log.i(TAG, "Disabled processor: $id")
    }

    fun isProcessorEnabled(id: String): Boolean = id in _activeProcessors.value

    fun getProcessor(id: String): MLKitProcessor? = processors[id]

    @Suppress("UNCHECKED_CAST")
    fun <T : MLKitProcessor> getProcessorAs(id: String): T? = processors[id] as? T

    // ── Frame Processing ─────────────────────────────────────────────────────

    /**
     * Process a bitmap through all active processors concurrently.
     * Each processor receives its own copy of the bitmap reference (they must not recycle it).
     *
     * @param source Where the frame came from ("pi_p2p", "android_camera", "document_scanner")
     */
    fun processFrame(bitmap: Bitmap, source: String) {
        val active = _activeProcessors.value
        if (active.isEmpty()) return

        scope.launch {
            val jobs = active.mapNotNull { id ->
                processors[id]?.let { proc ->
                    if (proc.acceptsSource(source)) {
                        async {
                            try {
                                val result = proc.process(bitmap, source)
                                if (result != null) {
                                    _latestResults.value = _latestResults.value + (id to result)
                                }
                                result
                            } catch (e: Exception) {
                                Log.e(TAG, "Processor $id error: ${e.message}")
                                null
                            }
                        }
                    } else null
                }
            }
            jobs.awaitAll()
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    fun shutdown() {
        processors.values.forEach { proc ->
            try { proc.close() } catch (_: Exception) {}
        }
        processors.clear()
        scope.cancel()
    }
}

// ═════════════════════════════════════════════════════════════════════════════
// Interfaces
// ═════════════════════════════════════════════════════════════════════════════

/**
 * Contract for an ML Kit processor that plugs into [MLKitPipeline].
 *
 * Implementors:
 * - [OcrProcessor] — Text Recognition v2
 * - Future: PoseProcessor, ImageLabeler, etc.
 */
interface MLKitProcessor {
    /** Unique identifier (e.g. "ocr", "pose", "doc_scanner"). */
    val id: String

    /** Human-readable name for UI display. */
    val displayName: String

    /** One-time initialization (load models, create recognizers). */
    fun init(context: Context)

    /**
     * Whether this processor accepts frames from the given source.
     * Default: accept all sources.
     */
    fun acceptsSource(source: String): Boolean = true

    /**
     * Process a single frame and return a result.
     * Must be safe to call from any coroutine context.
     * Return null if no meaningful result (e.g. no text found).
     */
    suspend fun process(bitmap: Bitmap, source: String): ProcessorResult?

    /** Release resources. */
    fun close()
}

/**
 * Base result type for all ML Kit processors.
 * Each processor subclasses this with its own data.
 */
open class ProcessorResult(
    val processorId: String,
    val timestamp: Long = System.currentTimeMillis(),
    val source: String = ""
)
