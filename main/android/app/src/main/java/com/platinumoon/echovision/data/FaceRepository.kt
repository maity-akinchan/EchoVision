package com.platinumoon.echovision.data

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.platinumoon.echovision.data.db.EchoVisionDatabase
import com.platinumoon.echovision.data.db.FaceEntry
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

private const val TAG = "FaceRepository"
private const val MAX_AUTO_FACES = 200
private const val FACE_DIR = "face_thumbnails"

/**
 * FaceRepository — manages face persistence in Room DB.
 *
 * Responsibilities:
 * - Auto-enroll unknown faces with incremental IDs (Person_001, Person_002, …)
 * - Re-identify: check if an unknown embedding matches any existing face
 * - User naming: assign a real name to an auto-enrolled face
 * - Thumbnail storage: 160×160 JPEG in app internal storage
 * - Pruning: cap at [MAX_AUTO_FACES], delete oldest unnamed when exceeded
 * - Migration: import legacy SharedPreferences faces on first run
 */
class FaceRepository(private val context: Context) {

    private val db = EchoVisionDatabase.getInstance(context)
    private val faceDao = db.faceDao()

    /** Directory for face thumbnail images. */
    private val thumbDir: File by lazy {
        File(context.filesDir, FACE_DIR).also { it.mkdirs() }
    }

    /** In-memory cache of all face embeddings for fast cosine lookups. */
    private var embeddingCache: MutableMap<Long, FloatArray> = mutableMapOf()
    private var cacheLoaded = false

    // ── Cache ─────────────────────────────────────────────────────────────────

    /** Load all face embeddings into memory. Call once at init. */
    suspend fun loadCache() {
        if (cacheLoaded) return
        val faces = faceDao.getAllFacesList()
        embeddingCache.clear()
        for (face in faces) {
            val emb = deserializeEmbedding(face.embedding)
            if (emb != null) {
                embeddingCache[face.id] = emb
            }
        }
        cacheLoaded = true
        Log.i(TAG, "Loaded ${embeddingCache.size} face embeddings into cache")
    }

    // ── Queries ───────────────────────────────────────────────────────────────

    fun allFaces(): Flow<List<FaceEntry>> = faceDao.getAllFaces()

    suspend fun allFacesList(): List<FaceEntry> = faceDao.getAllFacesList()

    suspend fun getById(id: Long): FaceEntry? = faceDao.getById(id)

    // ── Recognition ───────────────────────────────────────────────────────────

    /**
     * Attempt to recognise an embedding against all stored faces.
     *
     * @return Pair(faceId, displayName) if match found, null if truly unknown.
     */
    suspend fun recognize(embedding: FloatArray, threshold: Float = 0.82f): Pair<Long, String>? {
        if (!cacheLoaded) loadCache()

        var bestId: Long = -1
        var bestSim = -1f
        for ((id, stored) in embeddingCache) {
            val sim = cosineSimilarity(embedding, stored)
            if (sim > bestSim && sim > threshold) {
                bestSim = sim
                bestId = id
            }
        }

        if (bestId < 0) return null

        // Touch the face (update lastSeen)
        faceDao.touch(bestId)

        val face = faceDao.getById(bestId) ?: return null
        return Pair(face.id, face.displayName)
    }

    // ── Auto-Enroll ───────────────────────────────────────────────────────────

    /**
     * Auto-enroll a new unrecognised face.
     *
     * @param embedding The 512-float normalised face embedding.
     * @param thumbnail Optional 160×160 Bitmap to save as thumbnail.
     * @return The new FaceEntry (persisted to DB).
     */
    suspend fun autoEnroll(embedding: FloatArray, thumbnail: Bitmap? = null): FaceEntry {
        // Prune if at capacity
        val count = faceDao.count()
        if (count >= MAX_AUTO_FACES) {
            val excess = count - MAX_AUTO_FACES + 1
            faceDao.pruneOldestUnnamed(excess)
            Log.i(TAG, "Pruned $excess oldest unnamed faces (was $count)")
        }

        // Generate auto-name
        val maxIdx = faceDao.maxAutoNameIndex() ?: 0
        val autoName = "Person_%03d".format(maxIdx + 1)

        // Save thumbnail
        val thumbPath = if (thumbnail != null) {
            saveThumbnail(autoName, thumbnail)
        } else null

        val entry = FaceEntry(
            autoName = autoName,
            embedding = serializeEmbedding(embedding),
            thumbnailPath = thumbPath
        )
        val id = faceDao.upsert(entry)
        val saved = entry.copy(id = id)

        // Update cache
        embeddingCache[id] = embedding.copyOf()

        Log.i(TAG, "Auto-enrolled: $autoName (id=$id, thumbnail=${thumbPath != null})")
        return saved
    }

    // ── User Naming ───────────────────────────────────────────────────────────

    /** Assign a user-chosen name to an auto-enrolled face. */
    suspend fun setUserLabel(id: Long, name: String) {
        faceDao.setUserLabel(id, name)
        Log.i(TAG, "Named face id=$id as '$name'")
    }

    suspend fun getMostRecentUnnamedFace(): FaceEntry? {
        return faceDao.getMostRecentUnnamedFace()
    }

    // ── Delete ────────────────────────────────────────────────────────────────

    suspend fun delete(id: Long) {
        val face = faceDao.getById(id)
        if (face?.thumbnailPath != null) {
            try { File(face.thumbnailPath).delete() } catch (_: Exception) {}
        }
        faceDao.delete(id)
        embeddingCache.remove(id)
        Log.i(TAG, "Deleted face id=$id (${face?.displayName})")
    }

    // ── Migration from SharedPreferences ──────────────────────────────────────

    /**
     * Import faces from the legacy SharedPreferences store.
     * Only runs if DB is empty and prefs have data.
     */
    suspend fun migrateFromPrefsIfNeeded() {
        if (faceDao.count() > 0) return  // Already have faces in DB

        val prefs = context.getSharedPreferences("registered_faces", Context.MODE_PRIVATE)
        val all = prefs.all
        if (all.isEmpty()) return

        Log.i(TAG, "Migrating ${all.size} faces from SharedPreferences to Room DB")
        var idx = 0
        for ((name, value) in all) {
            if (value !is String) continue
            try {
                val samples = value.split(";").mapNotNull { sample ->
                    try {
                        val parts = sample.split(",").map { it.toFloat() }.toFloatArray()
                        if (parts.size == 512) parts else null
                    } catch (_: Exception) { null }
                }
                if (samples.isEmpty()) continue

                // Use the first sample as the primary embedding
                val emb = samples.first()
                idx++
                val autoName = "Person_%03d".format(idx)
                val entry = FaceEntry(
                    autoName = autoName,
                    userLabel = name,  // The prefs key IS the user-given name
                    embedding = serializeEmbedding(emb),
                    sampleCount = samples.size
                )
                val id = faceDao.upsert(entry)
                embeddingCache[id] = emb
                Log.i(TAG, "Migrated face: $name → $autoName (id=$id, ${samples.size} samples)")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to migrate face '$name': ${e.message}")
            }
        }
        Log.i(TAG, "Migration complete: $idx faces imported")
    }

    // ── Serialisation ─────────────────────────────────────────────────────────

    private fun serializeEmbedding(emb: FloatArray): String =
        emb.joinToString(",") { "%.6f".format(it) }

    private fun deserializeEmbedding(str: String): FloatArray? = try {
        val parts = str.split(",").map { it.toFloat() }.toFloatArray()
        if (parts.size == 512) parts else null
    } catch (_: Exception) { null }

    // ── Thumbnail ─────────────────────────────────────────────────────────────

    private fun saveThumbnail(name: String, bitmap: Bitmap): String? = try {
        val file = File(thumbDir, "${name}.jpg")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        }
        file.absolutePath
    } catch (e: Exception) {
        Log.w(TAG, "Failed to save thumbnail for $name: ${e.message}")
        null
    }

    // ── Math ──────────────────────────────────────────────────────────────────

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0f; var na = 0f; var nb = 0f
        for (i in a.indices) { dot += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        return if (na == 0f || nb == 0f) 0f else dot / (sqrt(na) * sqrt(nb))
    }
}
