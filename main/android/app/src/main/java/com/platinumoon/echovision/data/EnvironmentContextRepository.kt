package com.platinumoon.echovision.data

import android.content.Context
import com.platinumoon.echovision.data.db.EchoVisionDatabase
import com.platinumoon.echovision.data.db.DetectionEventEntity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * EnvironmentContextRepository — Maintains a rolling buffer of recent detection events.
 *
 * Feature 5: Voice Commands need recent context to answer user queries.
 * Keeps last 5 minutes of events in memory, exposed as StateFlow.
 *
 * Persists the last 10 events to Room DB for cross-session memory.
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
    private const val PERSIST_LIMIT = 10

    private val _events = MutableStateFlow<List<DetectionEvent>>(emptyList())
    val events: StateFlow<List<DetectionEvent>> = _events.asStateFlow()

    private var database: EchoVisionDatabase? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Initialize the repository, setting up the database connection and loading
     * the last 10 persisted events from the Room database.
     */
    fun init(context: Context) {
        database = EchoVisionDatabase.getInstance(context)
        scope.launch {
            try {
                val dbEvents = database?.detectionEventDao()?.getRecentList(PERSIST_LIMIT) ?: emptyList()
                val loadedEvents = dbEvents.map { entity ->
                    DetectionEvent(
                        timestamp = entity.timestamp,
                        detections = deserializeDetections(entity.detectionsJson),
                        ocrText = entity.ocrText,
                        geminiDescription = entity.geminiDescription
                    )
                }.reversed() // Put in chronological order for in-memory buffer
                
                // Set initial in-memory state
                _events.value = loadedEvents
            } catch (e: Exception) {
                android.util.Log.e("EnvironmentContextRepo", "Failed to load events from DB: ${e.message}")
            }
        }
    }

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

        // Persist to database
        database?.let { db ->
            scope.launch {
                try {
                    val entity = DetectionEventEntity(
                        timestamp = event.timestamp,
                        detectionsJson = serializeDetections(event.detections),
                        ocrText = event.ocrText,
                        geminiDescription = event.geminiDescription
                    )
                    db.detectionEventDao().insert(entity)
                    // Keep only last 10 persisted events
                    db.detectionEventDao().pruneOldEvents(PERSIST_LIMIT - 1)
                } catch (e: Exception) {
                    android.util.Log.e("EnvironmentContextRepo", "Failed to persist event to DB: ${e.message}")
                }
            }
        }
    }

    private fun serializeDetections(detections: List<Map<String, Any>>): String {
        val array = org.json.JSONArray()
        for (map in detections) {
            val obj = org.json.JSONObject()
            for ((key, value) in map) {
                obj.put(key, value)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun deserializeDetections(jsonStr: String): List<Map<String, Any>> {
        val list = mutableListOf<Map<String, Any>>()
        if (jsonStr.isBlank()) return list
        try {
            val array = org.json.JSONArray(jsonStr)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val map = mutableMapOf<String, Any>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    map[key] = obj.get(key)
                }
                list.add(map)
            }
        } catch (e: Exception) {
            android.util.Log.w("EnvironmentContextRepo", "Failed to deserialize detections: ${e.message}")
        }
        return list
    }
}
