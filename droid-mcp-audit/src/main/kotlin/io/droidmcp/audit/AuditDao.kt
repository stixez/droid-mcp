package io.droidmcp.audit

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Room DAO for [ToolCallAuditEntity], backing [RoomAuditSink]'s read/write/prune paths. */
@Dao
interface AuditDao {

    @Insert
    suspend fun insert(entry: ToolCallAuditEntity)

    /** Most recent calls first. */
    @Query("SELECT * FROM tool_call_audit ORDER BY timestamp DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<ToolCallAuditEntity>

    /** Reactive most-recent-first stream for a browse UI. */
    @Query("SELECT * FROM tool_call_audit ORDER BY timestamp DESC LIMIT :limit")
    fun observe(limit: Int): Flow<List<ToolCallAuditEntity>>

    /**
     * Newest-first stream narrowed by the non-null filters. [pattern] is a `LIKE` pattern (escape
     * with `\`) matched against the tool name and error; [argsPattern] is the same text as it appears
     * inside the stored arguments JSON (quotes, backslashes and newlines escaped).
     */
    @Query(
        """
        SELECT * FROM tool_call_audit
        WHERE (:client IS NULL OR client_label = :client)
          AND (:tool IS NULL OR tool_name = :tool)
          AND (:success IS NULL OR success = :success)
          AND (:pattern IS NULL OR tool_name LIKE :pattern ESCAPE '\'
               OR arguments_json LIKE :argsPattern ESCAPE '\' OR error_message LIKE :pattern ESCAPE '\')
        ORDER BY timestamp DESC LIMIT :limit
        """
    )
    fun observeFiltered(
        client: String?,
        tool: String?,
        success: Boolean?,
        pattern: String?,
        argsPattern: String?,
        limit: Int,
    ): Flow<List<ToolCallAuditEntity>>

    /** Every row matching the filters of [observeFiltered], oldest first, for an export. */
    @Query(
        """
        SELECT * FROM tool_call_audit
        WHERE (:client IS NULL OR client_label = :client)
          AND (:tool IS NULL OR tool_name = :tool)
          AND (:success IS NULL OR success = :success)
          AND (:pattern IS NULL OR tool_name LIKE :pattern ESCAPE '\'
               OR arguments_json LIKE :argsPattern ESCAPE '\' OR error_message LIKE :pattern ESCAPE '\')
        ORDER BY timestamp ASC
        """
    )
    suspend fun filtered(
        client: String?,
        tool: String?,
        success: Boolean?,
        pattern: String?,
        argsPattern: String?,
    ): List<ToolCallAuditEntity>

    /** Per-tool totals over the rows matching the filters of [observeFiltered], busiest first. */
    @Query(
        """
        SELECT tool_name AS toolName, COUNT(*) AS calls,
               SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END) AS failures,
               CAST(AVG(duration_ms) AS INTEGER) AS averageMs
        FROM tool_call_audit
        WHERE (:client IS NULL OR client_label = :client)
          AND (:tool IS NULL OR tool_name = :tool)
          AND (:success IS NULL OR success = :success)
          AND (:pattern IS NULL OR tool_name LIKE :pattern ESCAPE '\'
               OR arguments_json LIKE :argsPattern ESCAPE '\' OR error_message LIKE :pattern ESCAPE '\')
        GROUP BY tool_name ORDER BY calls DESC, tool_name
        """
    )
    fun observeStats(
        client: String?,
        tool: String?,
        success: Boolean?,
        pattern: String?,
        argsPattern: String?,
    ): Flow<List<ToolCallStats>>

    /** One client's rows oldest-first, for a per-client export. */
    @Query("SELECT * FROM tool_call_audit WHERE client_label = :client ORDER BY timestamp ASC")
    suspend fun allForClient(client: String): List<ToolCallAuditEntity>

    /** Each client's most recent call, over the whole retained history. */
    @Query("SELECT client_label AS clientLabel, MAX(timestamp) AS lastUsed FROM tool_call_audit GROUP BY client_label")
    fun observeLastUsed(): Flow<List<ClientLastUsed>>

    /** Tool names that appear in the log, alphabetically. */
    @Query("SELECT DISTINCT tool_name FROM tool_call_audit ORDER BY tool_name")
    fun observeToolNames(): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM tool_call_audit")
    fun observeCount(): Flow<Int>

    /** All rows oldest-first — used by JSON export. */
    @Query("SELECT * FROM tool_call_audit ORDER BY timestamp ASC")
    suspend fun all(): List<ToolCallAuditEntity>

    @Query("SELECT COUNT(*) FROM tool_call_audit")
    suspend fun count(): Int

    /** Drop rows recorded before [cutoff] (epoch millis). @return rows deleted. */
    @Query("DELETE FROM tool_call_audit WHERE timestamp < :cutoff")
    suspend fun deleteOlderThan(cutoff: Long): Int

    @Query("DELETE FROM tool_call_audit")
    suspend fun clear()
}
