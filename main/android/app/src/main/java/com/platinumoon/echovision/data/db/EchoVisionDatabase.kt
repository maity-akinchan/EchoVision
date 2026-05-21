package com.platinumoon.echovision.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

// ── Entity ────────────────────────────────────────────────────────────────────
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
    val geminiDescription: String?
)

// ── DAO ───────────────────────────────────────────────────────────────────────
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

// ── Database ──────────────────────────────────────────────────────────────────
@Database(entities = [ErrorLog::class, DetectionEventEntity::class], version = 2, exportSchema = false)
abstract class EchoVisionDatabase : RoomDatabase() {
    abstract fun errorLogDao(): ErrorLogDao
    abstract fun detectionEventDao(): DetectionEventDao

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
