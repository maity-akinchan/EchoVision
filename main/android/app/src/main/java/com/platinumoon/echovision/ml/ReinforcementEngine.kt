package com.platinumoon.echovision.ml

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import kotlin.math.roundToInt

private const val TAG = "ReinforcementEngine"

/**
 * ReinforcementEngine — adaptive parameter tuner for EchoVision face recognition.
 *
 * ## What it tunes
 *
 * ### Android-side (FaceRecognitionEngine)
 * | Parameter | Default | Range | What it fixes |
 * |---|---|---|---|
 * | `similarityThreshold` | 0.82 | 0.65–0.92 | Too many "Unrecognized" → lower; too many wrong IDs → raise |
 * | `minFaceSize` | 80 px | 40–160 px | Faces too far → lower; faces too close (clipped) → raise |
 * | `cropPaddingFactor` | 0.15 | 0.05–0.40 | Face head cut off at top → raise padding |
 * | `useFullFrameFallback` | true | bool | Allow full-frame fallback when upper-crop misses |
 *
 * ### Pi-side (sent via PiConnectionManager BLE command)
 * | Parameter | Default | Range | What it fixes |
 * |---|---|---|---|
 * | `inference_delay` | 0.05 s | 0.02–0.5 s | Slow processing → increase; too many dupes → increase |
 * | `motion_threshold` | 0.01 | 0.005–0.08 | Too sensitive motion gate → raise |
 * | `confidence_threshold` | 0.45 | 0.30–0.65 | Too many false detections → raise |
 *
 * ## Algorithm
 * Every [WINDOW_SIZE] face recognition events the engine evaluates:
 * - **miss rate**: ratio of zero-face-found events → lower minFaceSize
 * - **too-close rate**: ratio of faces with bbox > 60% frame width → increase cropPadding + raise minFaceSize
 * - **too-far rate**: ratio of faces with bbox < 8% frame width → lower minFaceSize + lower similarity threshold
 * - **unrecognized rate**: ratio "Unrecognized" among found-but-not-matched → adjust similarity
 * - **false-positive proxy**: if total found >> expected person count → raise Pi confidence threshold
 *
 * All parameter changes are:
 * 1. Logged with the reason
 * 2. Emitted via [status] StateFlow so the UI can display them
 * 3. Applied immediately to the engine via the provided callbacks
 * 4. (Pi params) sent over BLE as `update_settings` JSON
 */
class ReinforcementEngine {

    // ── Tunable parameters ────────────────────────────────────────────────────

    /** Current similarity threshold for face matching [0.65 – 0.92]. */
    var similarityThreshold: Float = 0.82f
        private set

    /** Minimum face bounding-box size in pixels before recognition is attempted [40–160]. */
    var minFaceSize: Int = 80
        private set

    /**
     * Fraction of person bounding-box used as padding when cropping from the full frame.
     * Larger values give the head more room above/below [0.05 – 0.40].
     */
    var cropPaddingFactor: Float = 0.15f
        private set

    /** When true, fall back to full-frame detection if upper-half crop misses. */
    var useFullFrameFallback: Boolean = true
        private set

    // Pi-side params (sent via BLE)
    private var piInferenceDelay: Float = 0.05f
    private var piMotionThreshold: Float = 0.01f
    private var piConfidenceThreshold: Float = 0.45f

    // ── Callbacks ─────────────────────────────────────────────────────────────

    /** Called when Android-side face engine params change. */
    var onParamsChanged: ((ReinforcementEngine) -> Unit)? = null

    /** Called when Pi-side settings should be pushed (receives a settings patch JSON string). */
    var onPiSettingsChanged: ((String) -> Unit)? = null

    // ── State flow for UI ──────────────────────────────────────────────────────

    private val _status = MutableStateFlow(ReinforcementStatus())
    val status: StateFlow<ReinforcementStatus> = _status

    // ── Event window ──────────────────────────────────────────────────────────

    private val WINDOW_SIZE = 20   // evaluate after every N events

    private var eventCount = 0
    private var missCount = 0             // no face found in frame at all
    private var mlkitMissCount = 0        // Pi detected person but MLKit found no face in crop
    private var tooCloseCount = 0         // face bbox fills > 60 % of frame width
    private var tooFarCount = 0           // face bbox < 8 % of frame width
    private var unrecognizedCount = 0     // face found but not matched
    private var recognizedCount = 0       // face found and matched
    private var totalFaceWidthRatio = 0f  // for average face size tracking

    // ── Public recording API ──────────────────────────────────────────────────

    /**
     * Record a case where the Pi confirmed a person is present but Android MLKit
     * could not find a face in the received crop (all 3 MLKit passes failed).
     * This is tracked separately from a general [recordMiss] because the root cause
     * is different: it's a face-angle / resolution / lighting issue in the crop
     * rather than an outright YOLOX miss.
     */
    fun recordMlKitMiss() {
        mlkitMissCount++
        tick()
    }

    /**
     * Record a face recognition miss (no face at all was detected in the frame).
     * [frameFaceWidthRatio] is the width of the person bounding-box / frame width (0..1).
     */
    fun recordMiss(frameFaceWidthRatio: Float = 0f) {
        missCount++
        totalFaceWidthRatio += frameFaceWidthRatio
        tick()
    }

    /**
     * Record a successful face detection with outcome.
     * @param recognized  true if the face was matched to a known person
     * @param faceWidthRatio  detected face bbox width / frame width (0..1)
     */
    fun recordDetection(recognized: Boolean, faceWidthRatio: Float) {
        totalFaceWidthRatio += faceWidthRatio
        when {
            faceWidthRatio > 0.60f -> tooCloseCount++
            faceWidthRatio < 0.08f -> tooFarCount++
        }
        if (recognized) recognizedCount++ else unrecognizedCount++
        tick()
    }

    // ── Private evaluation ────────────────────────────────────────────────────

    private fun tick() {
        eventCount++
        if (eventCount < WINDOW_SIZE) return
        evaluate()
        resetWindow()
    }

    private fun resetWindow() {
        eventCount = 0; missCount = 0; mlkitMissCount = 0; tooCloseCount = 0; tooFarCount = 0
        unrecognizedCount = 0; recognizedCount = 0; totalFaceWidthRatio = 0f
    }

    private fun evaluate() {
        val total = eventCount.toFloat().coerceAtLeast(1f)
        val missRate         = missCount         / total
        val mlkitMissRate    = mlkitMissCount    / total
        val tooCloseRate     = tooCloseCount     / total
        val tooFarRate       = tooFarCount       / total
        val unrecognizedRate = unrecognizedCount / (recognizedCount + unrecognizedCount).toFloat().coerceAtLeast(1f)
        val avgFaceWidth     = totalFaceWidthRatio / total

        val log = StringBuilder("RE eval [w=$WINDOW_SIZE]: ")
        log.append("miss=%.0f%% mlkitMiss=%.0f%% close=%.0f%% far=%.0f%% unrecog=%.0f%% avgW=%.2f".format(
            missRate*100, mlkitMissRate*100, tooCloseRate*100, tooFarRate*100, unrecognizedRate*100, avgFaceWidth))
        Log.d(TAG, log.toString())

        var paramsChanged = false
        var piChanged = false
        val reasons = mutableListOf<String>()

        // ── High MLKit miss rate: Pi finds person but Android loses face ─────
        // Blind embedding is already running but we can make it more likely to match:
        // lower similarity threshold + tell Pi to slow down (fewer redundant crops)
        if (mlkitMissRate > 0.40f) {
            val newSim = (similarityThreshold - 0.03f).coerceAtLeast(0.65f)
            if (newSim != similarityThreshold) {
                similarityThreshold = newSim
                reasons += "↓ sim→%.2f (mlkitMiss ${(mlkitMissRate*100).roundToInt()}%)".format(similarityThreshold)
                paramsChanged = true
            }
            // Raise crop padding so Pi sends more context around the face
            val newPad = (cropPaddingFactor + 0.05f).coerceAtMost(0.40f)
            if (newPad != cropPaddingFactor) {
                cropPaddingFactor = newPad
                reasons += "↑ cropPad→%.2f (mlkitMiss)".format(cropPaddingFactor)
                paramsChanged = true
            }
            // Slow Pi inference so the same person generates fewer but bigger crops
            val newDelay = (piInferenceDelay + 0.03f).coerceAtMost(0.50f)
            if (newDelay != piInferenceDelay) {
                piInferenceDelay = newDelay
                reasons += "↑ piDelay→%.2fs (mlkitMiss)".format(piInferenceDelay)
                piChanged = true
            }
        }

        // ── Too many misses → lower minFaceSize + loosen Pi confidence ────────
        if (missRate > 0.45f) {
            val newMin = (minFaceSize - 10).coerceAtLeast(40)
            if (newMin != minFaceSize) {
                minFaceSize = newMin
                reasons += "↓ minFace→${minFaceSize}px (miss rate ${(missRate*100).roundToInt()}%)"
                paramsChanged = true
            }
            val newConf = (piConfidenceThreshold - 0.03f).coerceAtLeast(0.30f)
            if (newConf != piConfidenceThreshold) {
                piConfidenceThreshold = newConf
                reasons += "↓ piConf→%.2f".format(piConfidenceThreshold)
                piChanged = true
            }
        }

        // ── Faces too far → lower minFaceSize + lower similarity ─────────────
        if (tooFarRate > 0.35f) {
            val newMin = (minFaceSize - 15).coerceAtLeast(40)
            if (newMin != minFaceSize) {
                minFaceSize = newMin
                reasons += "↓ minFace→${minFaceSize}px (far faces ${(tooFarRate*100).roundToInt()}%)"
                paramsChanged = true
            }
            val newSim = (similarityThreshold - 0.03f).coerceAtLeast(0.65f)
            if (newSim != similarityThreshold) {
                similarityThreshold = newSim
                reasons += "↓ sim→%.2f (far)".format(similarityThreshold)
                paramsChanged = true
            }
            // Raise Pi crop padding to give face more context
            val newPad = (cropPaddingFactor + 0.05f).coerceAtMost(0.40f)
            if (newPad != cropPaddingFactor) {
                cropPaddingFactor = newPad
                reasons += "↑ cropPad→%.2f (far)".format(cropPaddingFactor)
                paramsChanged = true
            }
        }

        // ── Faces too close → raise minFaceSize + increase padding ────────────
        if (tooCloseRate > 0.35f) {
            val newMin = (minFaceSize + 10).coerceAtMost(160)
            if (newMin != minFaceSize) {
                minFaceSize = newMin
                reasons += "↑ minFace→${minFaceSize}px (close faces ${(tooCloseRate*100).roundToInt()}%)"
                paramsChanged = true
            }
            // Reduce crop padding — we need less when face is close
            val newPad = (cropPaddingFactor - 0.03f).coerceAtLeast(0.05f)
            if (newPad != cropPaddingFactor) {
                cropPaddingFactor = newPad
                reasons += "↓ cropPad→%.2f (close)".format(cropPaddingFactor)
                paramsChanged = true
            }
        }

        // ── High unrecognized rate → carefully lower similarity threshold ─────
        if (unrecognizedRate > 0.65f && tooFarRate < 0.2f) {
            val newSim = (similarityThreshold - 0.02f).coerceAtLeast(0.65f)
            if (newSim != similarityThreshold) {
                similarityThreshold = newSim
                reasons += "↓ sim→%.2f (unrecog ${(unrecognizedRate*100).roundToInt()}%)".format(similarityThreshold)
                paramsChanged = true
            }
        }

        // ── Low unrecognized rate (system doing well) → slowly tighten ───────
        if (unrecognizedRate < 0.15f && recognizedCount >= 5) {
            val newSim = (similarityThreshold + 0.01f).coerceAtMost(0.92f)
            if (newSim != similarityThreshold) {
                similarityThreshold = newSim
                reasons += "↑ sim→%.2f (accurate)".format(similarityThreshold)
                paramsChanged = true
            }
        }

        // ── Avg face width very large → slow Pi inference (reduce duplicates) ─
        if (avgFaceWidth > 0.55f && piInferenceDelay < 0.20f) {
            piInferenceDelay = (piInferenceDelay + 0.02f).coerceAtMost(0.50f)
            reasons += "↑ piDelay→%.2fs (close scene)".format(piInferenceDelay)
            piChanged = true
        }

        // ── Avg face width tiny → speed up inference to catch more frames ─────
        if (avgFaceWidth < 0.10f && piInferenceDelay > 0.05f) {
            piInferenceDelay = (piInferenceDelay - 0.01f).coerceAtLeast(0.02f)
            reasons += "↓ piDelay→%.2fs (far scene)".format(piInferenceDelay)
            piChanged = true
        }

        if (reasons.isEmpty()) {
            reasons += "No adjustment needed"
        }

        val reasonStr = reasons.joinToString(" | ")
        Log.i(TAG, "Adjustment: $reasonStr")

        // Emit status to UI
        _status.value = ReinforcementStatus(
            similarityThreshold = similarityThreshold,
            minFaceSize = minFaceSize,
            cropPaddingFactor = cropPaddingFactor,
            piInferenceDelay = piInferenceDelay,
            piConfidenceThreshold = piConfidenceThreshold,
            lastAdjustmentReason = reasonStr,
            eventsSinceLastEval = 0
        )

        // Apply Android-side params
        if (paramsChanged) onParamsChanged?.invoke(this)

        // Push Pi-side params over BLE
        if (piChanged) {
            val patch = JSONObject().apply {
                put("inference_delay", piInferenceDelay.toDouble())
                put("motion_threshold", piMotionThreshold.toDouble())
                put("confidence_threshold", piConfidenceThreshold.toDouble())
            }
            val cmd = JSONObject().apply {
                put("action", "update_settings")
                put("data", patch)
            }
            onPiSettingsChanged?.invoke(cmd.toString())
        }
    }

    /** Update the current event progress counter in the status flow (for UI progress bar). */
    fun tickStatus() {
        _status.value = _status.value.copy(eventsSinceLastEval = eventCount)
    }

    /** Reset all counters and return params to defaults. */
    fun reset() {
        similarityThreshold = 0.82f
        minFaceSize = 80
        cropPaddingFactor = 0.15f
        useFullFrameFallback = true
        piInferenceDelay = 0.05f
        piMotionThreshold = 0.01f
        piConfidenceThreshold = 0.45f
        resetWindow()
        _status.value = ReinforcementStatus()
        onParamsChanged?.invoke(this)
        Log.i(TAG, "Parameters reset to defaults")
    }
}

/**
 * Snapshot of current reinforcement engine parameters for display in the UI.
 */
data class ReinforcementStatus(
    val similarityThreshold: Float = 0.82f,
    val minFaceSize: Int = 80,
    val cropPaddingFactor: Float = 0.15f,
    val piInferenceDelay: Float = 0.05f,
    val piConfidenceThreshold: Float = 0.45f,
    val lastAdjustmentReason: String = "Not started",
    val eventsSinceLastEval: Int = 0
)
