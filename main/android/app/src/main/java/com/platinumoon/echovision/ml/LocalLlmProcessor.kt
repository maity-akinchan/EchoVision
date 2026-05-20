package com.platinumoon.echovision.ml

import android.content.Context
import android.util.Log
import com.platinumoon.echovision.data.EnvironmentContextRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.nio.IntBuffer

private const val TAG = "LocalLlmProcessor"
private const val MODEL_ASSET = "gpt2_64-8bits.tflite"
private const val MIN_SCENE_INTERVAL_MS = 10_000L
private const val SCENE_CHANGE_THRESHOLD = 0.4f
private const val MAX_NEW_TOKENS = 30
private const val CTX_LEN = 64

/**
 * LocalLlmProcessor — On-device GPT-2 (64-token context, 8-bit) scene description.
 *
 * Uses gpt2_64-8bits.tflite from Android assets.
 * Tokenizes with a minimal BPE encoder loaded from gpt2_vocab.json + gpt2_merges.txt.
 * Runs greedy decoding for up to MAX_NEW_TOKENS tokens.
 * Description persists until scene changes (Jaccard distance > threshold).
 * Falls back to rule-based description if model fails.
 */
object LocalLlmProcessor {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _description = MutableStateFlow<String?>(null)
    val description: StateFlow<String?> = _description.asStateFlow()

    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private var interpreter: Interpreter? = null
    private var tokenizer: Gpt2Tokenizer? = null
    private var lastDescriptionMs = 0L
    private var lastLabelSet: Set<String> = emptySet()
    private var isInitializing = false

    fun init(context: Context) {
        if (isInitializing || _isAvailable.value) return
        isInitializing = true
        scope.launch {
            _isAvailable.value = tryInit(context)
            isInitializing = false
            Log.i(TAG, "GPT-2 TFLite available: ${_isAvailable.value}")
        }
    }

    private fun tryInit(context: Context): Boolean {
        return try {
            val buf = FileUtil.loadMappedFile(context, MODEL_ASSET)
            interpreter = Interpreter(buf, Interpreter.Options().apply { setNumThreads(2) })
            tokenizer = Gpt2Tokenizer.load(context)
            Log.i(TAG, "GPT-2 model loaded")
            true
        } catch (e: Exception) {
            Log.e(TAG, "GPT-2 init failed: ${e.message}")
            false
        }
    }

    fun processDetections(detectionsJson: String, knownFaces: List<String> = emptyList()) {
        val currentLabels = parseLabels(detectionsJson)
        if (currentLabels.isEmpty()) return

        val now = System.currentTimeMillis()
        if (!isSceneChanged(currentLabels) && (now - lastDescriptionMs) < MIN_SCENE_INTERVAL_MS) return

        lastLabelSet = currentLabels
        lastDescriptionMs = now

        scope.launch {
            val desc = if (_isAvailable.value) generateWithGpt2(currentLabels, knownFaces)
                       else generateRuleBased(currentLabels, knownFaces)
            if (desc != null) {
                _description.value = desc
                EnvironmentContextRepository.addGeminiEvent(desc)
            }
        }
    }

    fun onSceneChanged() {
        lastLabelSet = emptySet()
        lastDescriptionMs = 0L
        _description.value = null
    }

    private fun isSceneChanged(newLabels: Set<String>): Boolean {
        if (lastLabelSet.isEmpty()) return true
        val union = (lastLabelSet + newLabels).size.toFloat()
        val intersection = lastLabelSet.intersect(newLabels).size.toFloat()
        return (1f - intersection / union) > SCENE_CHANGE_THRESHOLD
    }

    // ── GPT-2 inference ───────────────────────────────────────────────────────

    private fun generateWithGpt2(labels: Set<String>, knownFaces: List<String>): String? {
        val tfl = interpreter ?: return generateRuleBased(labels, knownFaces)
        val tok = tokenizer ?: return generateRuleBased(labels, knownFaces)

        return try {
            // Build a completion-style prompt that GPT-2 can continue naturally
            val faceStr = if (knownFaces.isNotEmpty()) " ${knownFaces.first()} and" else ""
            val labelStr = labels.take(4).joinToString(", ")
            val prompt = "I see$faceStr $labelStr ahead."

            val inputIds = tok.encode(prompt).takeLast(CTX_LEN - MAX_NEW_TOKENS).toMutableList()
            val generated = mutableListOf<Int>()

            for (step in 0 until MAX_NEW_TOKENS) {
                val ctx = inputIds.takeLast(CTX_LEN).toIntArray()
                val padded = IntArray(CTX_LEN) { if (it < ctx.size) ctx[it] else 0 }

                val inputBuf = IntBuffer.wrap(padded)
                // Output: [1, CTX_LEN, 50257] logits
                val outputBuf = Array(1) { Array(CTX_LEN) { FloatArray(50257) } }

                tfl.run(inputBuf, outputBuf)

                // Greedy: pick argmax at last real position
                val pos = (ctx.size - 1).coerceAtLeast(0)
                val logits = outputBuf[0][pos]
                val nextToken = logits.indices.maxByOrNull { logits[it] } ?: break

                // Stop at EOS (50256) or newline token
                if (nextToken == 50256) break
                generated.add(nextToken)
                inputIds.add(nextToken)
            }

            val result = tok.decode(generated).trim()
            // Return the full sentence: prompt continuation
            val full = "$prompt ${result}".trim()
            full.take(200).ifBlank { null }
        } catch (e: Exception) {
            Log.e(TAG, "GPT-2 inference error: ${e.message}")
            generateRuleBased(labels, knownFaces)
        }
    }

    // ── Rule-based fallback ───────────────────────────────────────────────────

    private fun generateRuleBased(labels: Set<String>, knownFaces: List<String>): String? {
        if (labels.isEmpty()) return null
        val sb = StringBuilder()
        if (knownFaces.isNotEmpty()) sb.append("${knownFaces.first()} is nearby. ")
        val items = labels.take(3).toList()
        sb.append("I see ${items.joinToString(", ")} ahead.")
        return sb.toString()
    }

    private fun generateRuleBased(detectionsJson: String, knownFaces: List<String>): String? =
        generateRuleBased(parseLabels(detectionsJson), knownFaces)

    private fun parseLabels(detectionsJson: String): Set<String> = try {
        val arr = JSONArray(detectionsJson)
        (0 until arr.length()).map { arr.getJSONObject(it).optString("label", "") }
            .filter { it.isNotBlank() }.toSet()
    } catch (_: Exception) { emptySet() }

    fun shutdown() {
        interpreter?.close()
        scope.cancel()
    }

    // ── Minimal GPT-2 BPE Tokenizer ───────────────────────────────────────────

    /**
     * Minimal GPT-2 BPE tokenizer.
     * Loads vocab from gpt2_vocab.json and merges from gpt2_merges.txt in assets.
     * Only implements encode/decode — no special token handling beyond EOS.
     */
    class Gpt2Tokenizer private constructor(
        private val encoder: Map<String, Int>,
        private val decoder: Map<Int, String>,
        private val bpeRanks: Map<Pair<String, String>, Int>
    ) {
        private val byteEncoder = buildByteEncoder()
        private val byteDecoder = byteEncoder.entries.associate { (k, v) -> v to k }

        fun encode(text: String): List<Int> {
            val tokens = mutableListOf<Int>()
            // Simple word-level split (GPT-2 uses regex, this is a close approximation)
            val words = text.split(Regex("(?<=\\s)|(?=\\s)")).filter { it.isNotEmpty() }
            for (word in words) {
                val encoded = word.map { byteEncoder[it.code] ?: it.toString() }.joinToString("")
                val bpeTokens = bpe(encoded)
                tokens.addAll(bpeTokens.map { encoder[it] ?: 0 })
            }
            return tokens
        }

        fun decode(tokens: List<Int>): String {
            val text = tokens.mapNotNull { decoder[it] }.joinToString("")
            return text.map { byteDecoder[it.toString()]?.toChar() ?: it }.joinToString("")
        }

        private fun bpe(token: String): List<String> {
            if (token.length <= 1) return listOf(token)
            var word = token.map { it.toString() }
            var pairs = getPairs(word)
            while (pairs.isNotEmpty()) {
                val bigram = pairs.minByOrNull { bpeRanks[it] ?: Int.MAX_VALUE } ?: break
                if (!bpeRanks.containsKey(bigram)) break
                val (first, second) = bigram
                val newWord = mutableListOf<String>()
                var i = 0
                while (i < word.size) {
                    val subIdx = word.subList(i, word.size).indexOf(first)
                    val j = if (subIdx == -1) -1 else i + subIdx
                    if (j == -1) { newWord.addAll(word.subList(i, word.size)); break }
                    newWord.addAll(word.subList(i, j))
                    if (j < word.size - 1 && word[j + 1] == second) {
                        newWord.add(first + second); i = j + 2
                    } else {
                        newWord.add(word[j]); i = j + 1
                    }
                }
                word = newWord
                if (word.size == 1) break
                pairs = getPairs(word)
            }
            return word
        }

        private fun getPairs(word: List<String>): Set<Pair<String, String>> =
            (0 until word.size - 1).map { word[it] to word[it + 1] }.toSet()

        private fun buildByteEncoder(): Map<Int, String> {
            val bs = (('!' .code..'~'.code) + ('¡'.code..'¬'.code) + ('®'.code..'ÿ'.code)).toMutableList()
            val cs = bs.toMutableList()
            var n = 0
            for (b in 0..255) {
                if (b !in bs) { bs.add(b); cs.add(256 + n); n++ }
            }
            return bs.zip(cs.map { it.toChar().toString() }).toMap()
        }

        companion object {
            fun load(context: Context): Gpt2Tokenizer? {
                return try {
                    val vocabJson = context.assets.open("gpt2_vocab.json").bufferedReader().readText()
                    val vocabObj = JSONObject(vocabJson)
                    val encoder = mutableMapOf<String, Int>()
                    vocabObj.keys().forEach { k -> encoder[k] = vocabObj.getInt(k) }
                    val decoder = encoder.entries.associate { (k, v) -> v to k }

                    val mergesText = context.assets.open("gpt2_merges.txt").bufferedReader().readText()
                    val bpeRanks = mutableMapOf<Pair<String, String>, Int>()
                    mergesText.lines().drop(1).forEachIndexed { idx, line ->
                        val parts = line.trim().split(" ")
                        if (parts.size == 2) bpeRanks[parts[0] to parts[1]] = idx
                    }

                    Gpt2Tokenizer(encoder, decoder, bpeRanks)
                } catch (e: Exception) {
                    Log.e(TAG, "Tokenizer load failed: ${e.message}")
                    null
                }
            }
        }
    }
}
