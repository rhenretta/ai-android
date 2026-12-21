package com.personal.pixelagent.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Transaction
import androidx.room.TypeConverter
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

class RoomTypeConverters {
    @TypeConverter
    fun fromMemoryCategory(value: MemoryCategory): String = value.name

    @TypeConverter
    fun toMemoryCategory(value: String): MemoryCategory = MemoryCategory.valueOf(value)

    @TypeConverter
    fun fromTriageTier(value: TriageTier): String = value.name

    @TypeConverter
    fun toTriageTier(value: String): TriageTier = TriageTier.valueOf(value)

    @TypeConverter
    fun fromTurnModality(value: TurnModality): String = value.name

    @TypeConverter
    fun toTurnModality(value: String): TurnModality = TurnModality.valueOf(value)

    @TypeConverter
    fun fromTurnRole(value: TurnRole): String = value.name

    @TypeConverter
    fun toTurnRole(value: String): TurnRole = TurnRole.valueOf(value)

    @TypeConverter
    fun fromUndoActionType(value: UndoActionType): String = value.name

    @TypeConverter
    fun toUndoActionType(value: String): UndoActionType = UndoActionType.valueOf(value)
}

data class SavedNotificationUpdate(
    val recordId: Long,
    val previous: NotificationRecordEntity?,
    val superseded: List<NotificationRecordEntity>
)

data class SavedTextAlert(
    val sbnKey: String,
    val sender: String,
    val body: String,
    val threadMessagesJson: String,
    val postedAt: Long,
    val latestMessageAt: Long?,
    val tier: TriageTier,
    val clearedFromDigest: Boolean
)

@Dao
interface AgentDao {

    // ==================== MEMORIES ====================
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMemory(memory: MemoryEntity): Long

    @Query("SELECT * FROM memories WHERE id = :memoryId LIMIT 1")
    suspend fun getMemoryById(memoryId: Long): MemoryEntity?

    @Query("SELECT * FROM memories WHERE active = 1 ORDER BY updatedAt DESC")
    fun observeActiveMemories(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories WHERE active = 1 ORDER BY updatedAt DESC")
    suspend fun getActiveMemories(): List<MemoryEntity>

    @Query(
        """
        UPDATE memories
        SET category = :category,
            content = :content,
            sourceSummary = :sourceSummary,
            embeddingBlob = :embeddingBlob,
            active = 1,
            updatedAt = :now
        WHERE id = :memoryId
        """
    )
    suspend fun updateMemoryById(
        memoryId: Long,
        category: MemoryCategory,
        content: String,
        sourceSummary: String,
        embeddingBlob: ByteArray?,
        now: Long = System.currentTimeMillis()
    )

    @Query(
        """
        UPDATE memories
        SET embeddingBlob = :embeddingBlob
        WHERE id = :memoryId AND content = :content AND active = 1
          AND embeddingBlob IS :oldEmbeddingBlob
        """
    )
    suspend fun reindexMemory(
        memoryId: Long,
        content: String,
        oldEmbeddingBlob: ByteArray?,
        embeddingBlob: ByteArray
    )

    @Query("UPDATE memories SET active = 0, updatedAt = :now WHERE id = :memoryId")
    suspend fun deactivateMemory(memoryId: Long, now: Long = System.currentTimeMillis())

    @Query("UPDATE memories SET active = 1, updatedAt = :now WHERE id = :memoryId")
    suspend fun reactivateMemory(memoryId: Long, now: Long = System.currentTimeMillis())

    // ==================== NOTIFICATIONS ====================
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNotificationRecord(record: NotificationRecordEntity): Long

    @Query("SELECT * FROM notification_records WHERE id = :id LIMIT 1")
    suspend fun getNotificationById(id: Long): NotificationRecordEntity?

    @Query("SELECT * FROM notification_records WHERE id = :id")
    fun observeNotification(id: Long): Flow<List<NotificationRecordEntity>>

    // History includes previously reviewed rows. The Spam screen owns blocked items.
    @Query("""
        SELECT * FROM notification_records
        WHERE postedAt < :before AND tier != 'SPAM'
          AND (:query = '' OR instr(lower(sender), lower(:query)) > 0
               OR instr(lower(title), lower(:query)) > 0 OR instr(lower(body), lower(:query)) > 0
               OR instr(lower(appName), lower(:query)) > 0)
        ORDER BY postedAt DESC, id DESC LIMIT :limit
    """)
    fun observeNotificationHistory(before: Long, query: String, limit: Int): Flow<List<NotificationRecordEntity>>

    // Include cleared alerts and earlier versions. Spam rows only suppress matching inbox copies.
    @Query("""
        SELECT sbnKey, sender, body, threadMessagesJson, postedAt, latestMessageAt, tier, clearedFromDigest
        FROM notification_records
        WHERE packageName = 'com.google.android.apps.messaging'
          AND (category = 'msg' OR latestMessageAt IS NOT NULL)
          AND COALESCE(latestMessageAt, postedAt) >= :start
          AND COALESCE(latestMessageAt, postedAt) < :end
        ORDER BY COALESCE(latestMessageAt, postedAt) DESC, postedAt DESC, id DESC
        LIMIT :limit
    """)
    suspend fun savedTextAlerts(start: Long, end: Long, limit: Int): List<SavedTextAlert>

    @Query("SELECT * FROM notification_records WHERE sbnKey = :key ORDER BY postedAt DESC, id DESC LIMIT 1")
    suspend fun getLatestNotificationForKey(key: String): NotificationRecordEntity?

    @Query("SELECT * FROM notification_records WHERE sbnKey = :key AND clearedFromDigest = 0")
    suspend fun getOutstandingNotificationVersions(key: String): List<NotificationRecordEntity>

    @Query(
        """
        SELECT * FROM notification_records
        WHERE packageName = :packageName
          AND tier IN ('URGENT', 'PASSTHROUGH_ERROR')
          AND (clearedFromDigest = 0 OR postedAt > :includeClearedAfter)
        ORDER BY postedAt DESC, id DESC
        """
    )
    suspend fun getUrgentNotificationsForPackage(
        packageName: String,
        includeClearedAfter: Long? = null
    ): List<NotificationRecordEntity>

    @Transaction
    suspend fun saveNotificationUpdate(record: NotificationRecordEntity): SavedNotificationUpdate? {
        val latest = getLatestNotificationForKey(record.sbnKey)
        if (latest != null && latest.postedAt > record.postedAt) return null

        val previous = latest?.takeUnless {
            it.clearedFromDigest || (record.latestMessageAt != null && record.latestMessageAt != it.latestMessageAt)
        }
        val superseded = getOutstandingNotificationVersions(record.sbnKey).filter { it.id != previous?.id }
        val id = insertNotificationRecord(record.copy(id = previous?.id ?: 0))
        if (superseded.isNotEmpty()) markNotificationsSeen(superseded.map { it.id })
        return SavedNotificationUpdate(id, previous, superseded)
    }

    @Transaction
    suspend fun retireNotificationVersions(key: String, throughPostedAt: Long): List<NotificationRecordEntity> {
        val outstanding = getOutstandingNotificationVersions(key).filter { it.postedAt <= throughPostedAt }
        if (outstanding.isNotEmpty()) markNotificationsSeen(outstanding.map { it.id })
        return outstanding
    }

    @Query(
        """
        SELECT * FROM notification_records
        WHERE tier = 'SUMMARY' AND clearedFromDigest = 0
          AND id = ($LATEST_NOTIFICATION_ID)
        ORDER BY postedAt DESC, id DESC
        """
    )
    fun observeActiveDigestItems(): Flow<List<NotificationRecordEntity>>

    @Query("""
        SELECT * FROM notification_records
        WHERE tier IN ('URGENT', 'PASSTHROUGH_ERROR') AND clearedFromDigest = 0
          AND id = ($LATEST_NOTIFICATION_ID)
        ORDER BY postedAt DESC, id DESC
    """)
    fun observeActiveAlerts(): Flow<List<NotificationRecordEntity>>

    @Query(
        """
        SELECT * FROM notification_records
        WHERE tier = 'SUMMARY' AND clearedFromDigest = 0
          AND id = ($LATEST_NOTIFICATION_ID)
        ORDER BY postedAt DESC, id DESC
        """
    )
    suspend fun getActiveDigestItems(): List<NotificationRecordEntity>

    @Query(
        """
        SELECT * FROM notification_records
        WHERE tier = 'SPAM'
        ORDER BY postedAt DESC
        LIMIT 200
        """
    )
    fun observeSpamRecords(): Flow<List<NotificationRecordEntity>>

    @Query(
        """
        SELECT COUNT(*) FROM notification_records
        WHERE tier = 'SPAM' AND postedAt >= :sinceMillis
        """
    )
    fun observeSpamCountSince(sinceMillis: Long): Flow<Int>

    @Query("UPDATE notification_records SET clearedFromDigest = 1 WHERE tier = 'SUMMARY' AND clearedFromDigest = 0")
    suspend fun clearActiveDigest()

    @Transaction
    suspend fun clearDigestVersions(versions: Map<Long, Long>) {
        if (versions.isEmpty()) return
        getActiveDigestItems().forEach { record ->
            if (versions[record.id] == record.postedAt) {
                markNotificationVersionSeen(record.id, record.postedAt)
            }
        }
    }

    @Query(
        """
        SELECT * FROM notification_records
        WHERE packageName = :packageName
          AND clearedFromDigest = 0
          AND tier IN ('URGENT', 'PASSTHROUGH_ERROR', 'SUMMARY')
        ORDER BY postedAt DESC
        LIMIT 50
        """
    )
    suspend fun getUnseenNotificationsForPackage(packageName: String): List<NotificationRecordEntity>

    @Query(
        """
        SELECT * FROM notification_records
        WHERE clearedFromDigest = 0
          AND id = ($LATEST_NOTIFICATION_ID)
          AND tier IN ('URGENT', 'PASSTHROUGH_ERROR', 'SUMMARY')
        ORDER BY postedAt DESC
        LIMIT 100
        """
    )
    suspend fun getAllUnseenNotifications(): List<NotificationRecordEntity>

    @Query("UPDATE notification_records SET clearedFromDigest = 1 WHERE id IN (:ids)")
    suspend fun markNotificationsSeen(ids: List<Long>)

    @Query("UPDATE notification_records SET clearedFromDigest = 1 WHERE id = :id AND postedAt = :postedAt AND clearedFromDigest = 0")
    suspend fun markNotificationVersionSeen(id: Long, postedAt: Long): Int

    // Both directions use the original, uncleared snapshot. Android may reuse a
    // notification key, and an edit can even reuse the row id and timestamp.
    @Transaction
    suspend fun setInboxDismissed(shown: NotificationRecordEntity, dismissed: Boolean): Boolean {
        if (shown.clearedFromDigest || shown.tier == TriageTier.SPAM) return false
        val expected = if (dismissed) shown else shown.copy(clearedFromDigest = true)
        if (getLatestNotificationForKey(shown.sbnKey) != expected) return false
        if (dismissed) return markNotificationVersionSeen(shown.id, shown.postedAt) == 1
        updateNotificationTier(shown.id, shown.tier, cleared = false)
        return true
    }

    @Query("UPDATE notification_records SET tier = :newTier, clearedFromDigest = :cleared WHERE id = :id")
    suspend fun updateNotificationTier(id: Long, newTier: TriageTier, cleared: Boolean = false)

    @Query("DELETE FROM notification_records WHERE tier = 'SPAM'")
    suspend fun purgeAllSpam()

    @Query(
        """
        SELECT * FROM notification_records
        WHERE (:tierFilter IS NULL OR tier = :tierFilter)
          AND (
              :searchQuery = '' OR
              title LIKE '%' || :searchQuery || '%' OR
              body LIKE '%' || :searchQuery || '%' OR
              sender LIKE '%' || :searchQuery || '%' OR
              appName LIKE '%' || :searchQuery || '%'
          )
        ORDER BY postedAt DESC
        LIMIT :limit
        """
    )
    suspend fun searchNotifications(
        searchQuery: String,
        tierFilter: TriageTier?,
        limit: Int = 25
    ): List<NotificationRecordEntity>

    @Query(
        """
        SELECT * FROM notification_records
        WHERE packageName = :packageName
          AND (sender = :sender OR (:shortcutId IS NOT NULL AND shortcutId = :shortcutId))
        ORDER BY postedAt DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentThreadNotifications(
        packageName: String,
        sender: String,
        shortcutId: String?,
        limit: Int = 8
    ): List<NotificationRecordEntity>

    // ==================== SENDER ENGAGEMENT & 3RD-PARTY SCREEN THREADS ====================
    @Query("SELECT * FROM sender_engagement WHERE senderKey = :senderKey LIMIT 1")
    suspend fun getSenderEngagement(senderKey: String): SenderEngagementEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSenderEngagement(entity: SenderEngagementEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertScreenThreadSnapshot(snapshot: ScreenThreadSnapshotEntity)

    @Query(
        """
        SELECT * FROM screen_thread_snapshots
        WHERE packageName = :packageName
        ORDER BY capturedAt DESC
        LIMIT :limit
        """
    )
    suspend fun getRecentScreenSnapshotsForApp(
        packageName: String,
        limit: Int = 5
    ): List<ScreenThreadSnapshotEntity>

    // ==================== CONVERSATION TURNS ====================
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertConversationTurn(turn: ConversationTurnEntity): Long

    @Query("SELECT * FROM (SELECT * FROM conversation_turns WHERE role = 'ACTION_RECEIPT' ORDER BY timestamp DESC LIMIT 150) ORDER BY timestamp ASC")
    fun observeConversationTimeline(): Flow<List<ConversationTurnEntity>>

    @Query("SELECT * FROM conversation_turns WHERE role IN ('USER', 'ASSISTANT') ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentDialogueTurns(limit: Int = 16): List<ConversationTurnEntity>

    @Query("SELECT * FROM conversation_turns WHERE id = :turnId LIMIT 1")
    suspend fun getConversationTurnById(turnId: Long): ConversationTurnEntity?

    @Query("UPDATE conversation_turns SET undone = 1 WHERE id = :turnId")
    suspend fun markTurnUndone(turnId: Long)

    // ==================== EPISTEMIC TRACE LOGS ====================
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTraceLog(trace: TraceLogEntity): Long

    @Query("SELECT * FROM trace_logs ORDER BY timestamp DESC LIMIT 100")
    fun observeRecentTraces(): Flow<List<TraceLogEntity>>

    // ==================== PRIVATE MODE BOUNDARIES & PERMANENT ERASURE ====================
    @Query("SELECT MAX(id) FROM conversation_turns")
    suspend fun getMaxConversationTurnId(): Long?

    @Query("SELECT MAX(id) FROM memories")
    suspend fun getMaxMemoryId(): Long?

    @Query("SELECT MAX(id) FROM trace_logs")
    suspend fun getMaxTraceId(): Long?

    @Query("DELETE FROM conversation_turns WHERE id >= :startTurnId")
    suspend fun deleteConversationTurnsFrom(startTurnId: Long)

    @Query("DELETE FROM memories WHERE id > :startMemoryId")
    suspend fun deleteMemoriesAfter(startMemoryId: Long)

    @Query("DELETE FROM trace_logs WHERE id > :startTraceId AND subsystem != 'TRIAGE'")
    suspend fun deleteNonTriageTracesAfter(startTraceId: Long)

    @RawQuery
    suspend fun executePragma(query: SupportSQLiteQuery): Int
}

private const val LATEST_NOTIFICATION_ID =
    "SELECT newer.id FROM notification_records newer " +
        "WHERE newer.sbnKey = notification_records.sbnKey " +
        "ORDER BY newer.postedAt DESC, newer.id DESC LIMIT 1"
