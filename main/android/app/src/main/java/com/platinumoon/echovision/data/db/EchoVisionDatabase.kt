package com.platinumoon.echovision.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

// ── Entities ──────────────────────────────────────────────────────────────────

@Entity(tableName = "error_logs")
data class ErrorLog(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val code: String,
    val message: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val resolved: Boolean = false
)

@Entity(tableName = "detection_events")
data class DetectionEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    val detectionsJson: String,
    val ocrText: String?,
    val geminiDescription: String?,
    val faceIdsJson: String? = null
)

/**
 * FaceEntry — Persisted face embedding for recognition.
 *
 * Auto-enrolled faces get an autoName like "Person_001".
 * Users can assign a real name via FacesScreen (stored in userLabel).
 * The display name is: userLabel ?: autoName.
 */
@Entity(tableName = "faces")
data class FaceEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** Auto-generated name: "Person_001", "Person_002", etc. */
    val autoName: String,
    /** User-assigned name. Null until the user names this person. */
    val userLabel: String? = null,
    /** 512-float embedding serialised as comma-separated string. */
    val embedding: String,
    /** Path to 160×160 JPEG thumbnail in app internal storage. */
    val thumbnailPath: String? = null,
    val firstSeen: Long = System.currentTimeMillis(),
    val lastSeen: Long = System.currentTimeMillis(),
    val sampleCount: Int = 1
) {
    /** The name to display and speak aloud. */
    val displayName: String get() = userLabel ?: autoName
}

// ── DAOs ──────────────────────────────────────────────────────────────────────

@Dao
interface ErrorLogDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: ErrorLog)

    @Query("SELECT * FROM error_logs ORDER BY timestampMs DESC LIMIT :limit")
    fun getRecent(limit: Int = 100): Flow<List<ErrorLog>>

    @Query("UPDATE error_logs SET resolved = 1 WHERE id = :id")
    suspend fun markResolved(id: Long)

    @Query("DELETE FROM error_logs WHERE timestampMs < :olderThanMs")
    suspend fun pruneOlderThan(olderThanMs: Long)
}

@Dao
interface DetectionEventDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: DetectionEventEntity)

    @Query("SELECT * FROM detection_events ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentList(limit: Int): List<DetectionEventEntity>

    @Query("DELETE FROM detection_events WHERE timestamp < (SELECT timestamp FROM detection_events ORDER BY timestamp DESC LIMIT 1 OFFSET :offset)")
    suspend fun pruneOldEvents(offset: Int)
}

@Dao
interface FaceDao {
    @Query("SELECT * FROM faces ORDER BY lastSeen DESC")
    fun getAllFaces(): Flow<List<FaceEntry>>

    @Query("SELECT * FROM faces ORDER BY lastSeen DESC")
    suspend fun getAllFacesList(): List<FaceEntry>

    @Query("SELECT * FROM faces WHERE id = :id")
    suspend fun getById(id: Long): FaceEntry?

    @Query("SELECT * FROM faces WHERE userLabel IS NULL ORDER BY lastSeen DESC LIMIT 1")
    suspend fun getMostRecentUnnamedFace(): FaceEntry?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(face: FaceEntry): Long

    @Query("UPDATE faces SET userLabel = :name, lastSeen = :now WHERE id = :id")
    suspend fun setUserLabel(id: Long, name: String, now: Long = System.currentTimeMillis())

    @Query("UPDATE faces SET lastSeen = :now, sampleCount = sampleCount + 1 WHERE id = :id")
    suspend fun touch(id: Long, now: Long = System.currentTimeMillis())

    @Query("DELETE FROM faces WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("SELECT COUNT(*) FROM faces")
    suspend fun count(): Int

    /** Auto-increment counter: highest autoName number currently in DB. */
    @Query("SELECT MAX(CAST(SUBSTR(autoName, 8) AS INTEGER)) FROM faces WHERE autoName LIKE 'Person_%'")
    suspend fun maxAutoNameIndex(): Int?

    /** Prune oldest auto-enrolled (unnamed) faces when DB exceeds capacity. */
    @Query("DELETE FROM faces WHERE id IN (SELECT id FROM faces WHERE userLabel IS NULL ORDER BY lastSeen ASC LIMIT :count)")
    suspend fun pruneOldestUnnamed(count: Int)
}

// ── Database ──────────────────────────────────────────────────────────────────

@Database(
    entities = [ErrorLog::class, DetectionEventEntity::class, FaceEntry::class],
    version = 3,
    exportSchema = false
)
abstract class EchoVisionDatabase : RoomDatabase() {
    abstract fun errorLogDao(): ErrorLogDao
    abstract fun detectionEventDao(): DetectionEventDao
    abstract fun faceDao(): FaceDao

    companion object {
        @Volatile private var INSTANCE: EchoVisionDatabase? = null

        fun getInstance(context: android.content.Context): EchoVisionDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    EchoVisionDatabase::class.java,
                    "echovision.db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
    }
}
