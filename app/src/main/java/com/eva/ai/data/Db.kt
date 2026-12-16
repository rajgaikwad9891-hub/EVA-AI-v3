package com.eva.ai.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val updatedAt: Long,
    val voice: Boolean = false
)

@Entity(tableName = "messages", indices = [Index("sessionId")])
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val role: String,          // "user" | "model"
    val text: String,
    val live: Boolean = false, // true = real-time data fetched from an API (not AI knowledge)
    val ts: Long
)

@Entity(tableName = "notes")
data class NoteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val body: String,
    val isTodo: Boolean = false,
    val done: Boolean = false,
    val updatedAt: Long
)

@Entity(tableName = "reminders")
data class ReminderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
    val triggerAt: Long,
    val done: Boolean = false
)

@Dao
interface EvaDao {
    // sessions + messages
    @Insert suspend fun insertSession(s: SessionEntity): Long
    @Query("UPDATE sessions SET updatedAt = :t, title = :title WHERE id = :id")
    suspend fun touchSession(id: Long, title: String, t: Long)
    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC")
    fun sessions(): Flow<List<SessionEntity>>
    @Query(
        "SELECT DISTINCT s.* FROM sessions s LEFT JOIN messages m ON m.sessionId = s.id " +
            "WHERE s.title LIKE '%' || :q || '%' OR m.text LIKE '%' || :q || '%' ORDER BY s.updatedAt DESC"
    )
    fun searchSessions(q: String): Flow<List<SessionEntity>>
    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun session(id: Long): SessionEntity?
    @Query("SELECT * FROM messages WHERE sessionId = :sid ORDER BY id ASC")
    suspend fun messages(sid: Long): List<MessageEntity>
    @Insert suspend fun insertMessage(m: MessageEntity): Long
    @Query("DELETE FROM messages WHERE sessionId = :sid") suspend fun deleteMessages(sid: Long)
    @Query("DELETE FROM sessions WHERE id = :sid") suspend fun deleteSession(sid: Long)
    @Query("DELETE FROM messages") suspend fun deleteAllMessages()
    @Query("DELETE FROM sessions") suspend fun deleteAllSessions()

    // notes / todos
    @Query("SELECT * FROM notes ORDER BY updatedAt DESC") fun notes(): Flow<List<NoteEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsertNote(n: NoteEntity): Long
    @Query("DELETE FROM notes WHERE id = :id") suspend fun deleteNote(id: Long)

    // reminders
    @Query("SELECT * FROM reminders ORDER BY triggerAt ASC") fun reminders(): Flow<List<ReminderEntity>>
    @Insert suspend fun insertReminder(r: ReminderEntity): Long
    @Query("DELETE FROM reminders WHERE id = :id") suspend fun deleteReminder(id: Long)
    @Query("UPDATE reminders SET done = 1 WHERE id = :id") suspend fun markReminderDone(id: Long)
}

@Database(
    entities = [SessionEntity::class, MessageEntity::class, NoteEntity::class, ReminderEntity::class],
    version = 1,
    exportSchema = false
)
abstract class EvaDb : RoomDatabase() {
    abstract fun dao(): EvaDao
}
