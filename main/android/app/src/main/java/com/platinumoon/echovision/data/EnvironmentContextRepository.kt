package com.platinumoon.echovision.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * EnvironmentContextRepository — Maintains a rolling buffer of recent detection events.
 *
 * Feature 5: Voice Commands need recent context to answer user queries.
 * Keeps last 5 minutes of events in memory, exposed as StateFlow.
 *
 * NOTE: For cross-session memory, persist last 10 events to Room DB.
 * This is left as a TODO for the Room integration (requires DB schema migration).
 */
data class DetectionEvent(
    val timestamp: Long = System.currentTimeMillis(),
    val detections: List<Map<String, Any>> = emptyList(),
    val ocrText: String? = null,
    val geminiDescription: String? = null
)

object EnvironmentContextRepository {

    private const val MAX_AGE_MS = 5 * 60 * 1000L  // 5 minutes
    private const val MAX_EVENTS = 200

    private val _events = MutableStateFlow<List<DetectionEvent>>(emptyList())
    val events: StateFlow<List<DetectionEvent>> = _events.asStateFlow()

    /**
     * Add a new detection event from Pi environment data.
     */
    fun addDetectionEvent(detections: List<Map<String, Any>>) {
        val event = DetectionEvent(detections = detections)
        pruneAndAdd(event)
    }

    /**
     * Add an OCR result event.
     */
    fun addOcrEvent(text: String) {
        val event = DetectionEvent(ocrText = text)
        pruneAndAdd(event)
    }

    /**
     * Add a Gemini description event.
     */
    fun addGeminiEvent(description: String, detections: List<Map<String, Any>> = emptyList()) {
        val event = DetectionEvent(detections = detections, geminiDescription = description)
        pruneAndAdd(event)
    }

    /**
     * Get the last N seconds of detection events for query context.
     */
    fun getRecentEvents(lastSeconds: Int = 60): List<DetectionEvent> {
        val cutoff = System.currentTimeMillis() - (lastSeconds * 1000L)
        return _events.value.filter { it.timestamp >= cutoff }
    }

    /**
     * Get a text summary of recent context (for Gemini/voice query prompt).
     */
    fun getContextSummary(lastSeconds: Int = 60): String {
        val recent = getRecentEvents(lastSeconds)
        if (recent.isEmpty()) return "No recent observations."

        val sb = StringBuilder()

        // Aggregate detections
        val allLabels = mutableMapOf<String, Int>()
        recent.forEach { event ->
            event.detections.forEach { det ->
                val label = det["label"]?.toString() ?: return@forEach
                allLabels[label] = (allLabels[label] ?: 0) + 1
            }
        }
        if (allLabels.isNotEmpty()) {
            sb.append("Recently seen: ")
            sb.append(allLabels.entries.sortedByDescending { it.value }
                .joinToString(", ") { "${it.key} (${it.value}x)" })
            sb.append(". ")
        }

        // Latest Gemini description
        val lastGemini = recent.lastOrNull { it.geminiDescription != null }
        if (lastGemini != null) {
            sb.append("Last scene: ${lastGemini.geminiDescription} ")
        }

        // Latest OCR
        val lastOcr = recent.lastOrNull { it.ocrText != null }
        if (lastOcr != null) {
            sb.append("Text seen: ${lastOcr.ocrText?.take(100)} ")
        }

        return sb.toString().trim()
    }

    private fun pruneAndAdd(event: DetectionEvent) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        val pruned = _events.value.filter { it.timestamp >= cutoff }.takeLast(MAX_EVENTS - 1)
        _events.value = pruned + event
    }
}
