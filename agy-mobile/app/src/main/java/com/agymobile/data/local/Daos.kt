package com.agymobile.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ServerDao {
    @Query("SELECT * FROM servers ORDER BY created_at ASC")
    fun observeAll(): Flow<List<ServerEntity>>

    @Query("SELECT * FROM servers ORDER BY created_at ASC")
    suspend fun getAll(): List<ServerEntity>

    @Query("SELECT * FROM servers WHERE id = :serverId LIMIT 1")
    suspend fun getById(serverId: String): ServerEntity?

    @Query("SELECT * FROM servers WHERE base_url = :baseUrl LIMIT 1")
    suspend fun getByBaseUrl(baseUrl: String): ServerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(server: ServerEntity)

    @Query("UPDATE servers SET last_acked_seq = :seq WHERE id = :serverId AND last_acked_seq < :seq")
    suspend fun advanceLastAckedSeq(serverId: String, seq: Long)

    @Query("UPDATE servers SET last_acked_seq = :seq WHERE id = :serverId")
    suspend fun setLastAckedSeq(serverId: String, seq: Long)

    @Query("UPDATE servers SET auth_status = :authStatus, agy_ready = :agyReady WHERE id = :serverId")
    suspend fun updateAuthStatus(serverId: String, authStatus: String, agyReady: Boolean)

    @Query("SELECT last_acked_seq FROM servers WHERE id = :serverId LIMIT 1")
    suspend fun getLastAckedSeq(serverId: String): Long?

    @Query(
        """
        UPDATE servers
        SET is_online = :isOnline,
            last_seen_at = :lastSeenAt,
            agy_version = :agyVersion,
            bridge_version = :bridgeVersion,
            auth_status = :authStatus,
            agy_ready = :agyReady,
            active_task_count = :activeTaskCount,
            pending_permission_count = :pendingPermissionCount
        WHERE id = :serverId
        """
    )
    suspend fun updateServerInfo(
        serverId: String,
        isOnline: Boolean,
        lastSeenAt: Long,
        agyVersion: String,
        bridgeVersion: String,
        authStatus: String,
        agyReady: Boolean,
        activeTaskCount: Int,
        pendingPermissionCount: Int
    )

    @Query("UPDATE servers SET is_online = :isOnline WHERE id = :serverId")
    suspend fun updateOnlineState(serverId: String, isOnline: Boolean)

    @Query("UPDATE servers SET last_connected_at = :lastConnectedAt WHERE id = :serverId")
    suspend fun updateLastConnectedAt(serverId: String, lastConnectedAt: Long)

    @Query("DELETE FROM servers WHERE id = :serverId")
    suspend fun deleteById(serverId: String)
}

@Dao
interface ProjectDao {
    @Query("SELECT * FROM projects WHERE server_id = :serverId ORDER BY name ASC")
    fun observeByServer(serverId: String): Flow<List<ProjectEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(projects: List<ProjectEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(project: ProjectEntity)

    @Query("DELETE FROM projects WHERE server_id = :serverId AND id = :projectId")
    suspend fun deleteById(serverId: String, projectId: String)

    @Query("DELETE FROM projects WHERE server_id = :serverId")
    suspend fun deleteByServer(serverId: String)

    @Transaction
    suspend fun replaceForServer(serverId: String, projects: List<ProjectEntity>) {
        deleteByServer(serverId)
        if (projects.isNotEmpty()) {
            insertAll(projects)
        }
    }
}

@Dao
interface SessionDao {
    @Query(
        """
        SELECT * FROM sessions
        WHERE server_id = :serverId
        ORDER BY archived ASC,
            CASE status
                WHEN 'waiting_permission' THEN 0
                WHEN 'waiting-permission' THEN 0
                WHEN 'error' THEN 1
                WHEN 'failed' THEN 1
                WHEN 'running' THEN 2
                ELSE 3
            END ASC,
            pinned DESC,
            pinned_at DESC,
            updated_at DESC
        """
    )
    fun observeByServer(serverId: String): Flow<List<SessionEntity>>

    @Query(
        """
        SELECT * FROM sessions
        WHERE server_id = :serverId
        ORDER BY archived ASC,
            CASE status
                WHEN 'waiting_permission' THEN 0
                WHEN 'waiting-permission' THEN 0
                WHEN 'error' THEN 1
                WHEN 'failed' THEN 1
                WHEN 'running' THEN 2
                ELSE 3
            END ASC,
            pinned DESC,
            pinned_at DESC,
            updated_at DESC
        """
    )
    suspend fun getByServer(serverId: String): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE server_id = :serverId AND session_id = :sessionId LIMIT 1")
    suspend fun getById(serverId: String, sessionId: String): SessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: SessionEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(sessions: List<SessionEntity>)

    @Query("UPDATE sessions SET status = :status, updated_at = :updatedAt WHERE server_id = :serverId AND session_id = :sessionId")
    suspend fun updateStatus(serverId: String, sessionId: String, status: String, updatedAt: String)

    @Query(
        """
        UPDATE sessions
        SET title = :title,
            pinned = :pinned,
            pinned_at = :pinnedAt,
            archived = :archived,
            archived_at = :archivedAt,
            updated_at = CASE WHEN :updatedAt != '' THEN :updatedAt ELSE updated_at END
        WHERE server_id = :serverId AND session_id = :sessionId
        """
    )
    suspend fun updateSessionMeta(
        serverId: String,
        sessionId: String,
        title: String,
        pinned: Boolean,
        pinnedAt: String,
        archived: Boolean,
        archivedAt: String,
        updatedAt: String = ""
    )

    @Query(
        """
        UPDATE sessions
        SET model = CASE WHEN :model != '' THEN :model ELSE model END,
            thinking_level = CASE WHEN :thinkingLevel != '' THEN :thinkingLevel ELSE thinking_level END,
            mode = CASE WHEN :mode != '' THEN :mode ELSE mode END,
            updated_at = :updatedAt
        WHERE server_id = :serverId AND session_id = :sessionId
        """
    )
    suspend fun updateConfig(
        serverId: String,
        sessionId: String,
        model: String,
        thinkingLevel: String,
        mode: String,
        updatedAt: String
    )

    @Query(
        """
        UPDATE sessions
        SET context_usage_json = :contextUsageJson,
            updated_at = CASE WHEN :updatedAt != '' THEN :updatedAt ELSE updated_at END
        WHERE server_id = :serverId AND session_id = :sessionId
        """
    )
    suspend fun updateContextUsage(
        serverId: String,
        sessionId: String,
        contextUsageJson: String,
        updatedAt: String
    )

    @Query(
        """
        UPDATE sessions
        SET metrics_json = :metricsJson,
            updated_at = CASE WHEN :updatedAt != '' THEN :updatedAt ELSE updated_at END
        WHERE server_id = :serverId AND session_id = :sessionId
        """
    )
    suspend fun updateSessionMetrics(
        serverId: String,
        sessionId: String,
        metricsJson: String,
        updatedAt: String
    )

    @Query(
        """
        UPDATE sessions
        SET auto_approve_all = :autoApproveAll,
            updated_at = CASE WHEN :updatedAt != '' THEN :updatedAt ELSE updated_at END
        WHERE server_id = :serverId AND session_id = :sessionId
        """
    )
    suspend fun updateAutoApproveAll(
        serverId: String,
        sessionId: String,
        autoApproveAll: Boolean,
        updatedAt: String
    )

    @Query(
        """
        UPDATE sessions
        SET agent_activity_json = :agentActivityJson,
            subagent_count = :subagentCount,
            running_subagent_count = :runningSubagentCount,
            has_swarm = :hasSwarm,
            swarm_working_count = :swarmWorkingCount,
            swarm_member_count = :swarmMemberCount,
            updated_at = CASE WHEN :updatedAt != '' THEN :updatedAt ELSE updated_at END
        WHERE server_id = :serverId AND session_id = :sessionId
        """
    )
    suspend fun updateAgentActivity(
        serverId: String,
        sessionId: String,
        agentActivityJson: String,
        subagentCount: Int,
        runningSubagentCount: Int,
        hasSwarm: Boolean,
        swarmWorkingCount: Int,
        swarmMemberCount: Int,
        updatedAt: String
    )

    @Query("SELECT agent_activity_json FROM sessions WHERE server_id = :serverId AND session_id = :sessionId LIMIT 1")
    fun observeAgentActivityJson(serverId: String, sessionId: String): Flow<String?>

    @Query("DELETE FROM sessions WHERE server_id = :serverId AND session_id = :sessionId")
    suspend fun deleteById(serverId: String, sessionId: String)

    @Query("DELETE FROM sessions WHERE server_id = :serverId")
    suspend fun deleteByServer(serverId: String)

    @Transaction
    suspend fun replaceForServer(serverId: String, sessions: List<SessionEntity>) {
        deleteByServer(serverId)
        if (sessions.isNotEmpty()) {
            upsertAll(sessions)
        }
    }

    @Query("SELECT COUNT(*) FROM sessions WHERE status IN ('running', 'waiting_permission', 'waiting-permission')")
    fun observeGlobalActiveTaskCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM sessions WHERE status = 'running'")
    fun observeGlobalRunningCount(): Flow<Int>
}

@Dao
interface CachedEventDao {
    @Query("SELECT * FROM cached_events WHERE server_id = :serverId AND session_id = :sessionId ORDER BY seq ASC")
    fun observeBySession(serverId: String, sessionId: String): Flow<List<CachedEventEntity>>

    @Query("SELECT * FROM cached_events WHERE server_id = :serverId AND session_id = :sessionId ORDER BY seq ASC")
    suspend fun getBySession(serverId: String, sessionId: String): List<CachedEventEntity>

    @Query("SELECT COALESCE(MAX(seq), 0) FROM cached_events WHERE server_id = :serverId AND session_id = :sessionId")
    suspend fun getMaxSeqForSession(serverId: String, sessionId: String): Long

    @Query("SELECT COALESCE(MAX(seq), 0) FROM cached_events WHERE server_id = :serverId")
    suspend fun getMaxSeqForServer(serverId: String): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(event: CachedEventEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(events: List<CachedEventEntity>)

    @Query("DELETE FROM cached_events WHERE server_id = :serverId AND session_id = :sessionId")
    suspend fun deleteBySession(serverId: String, sessionId: String)

    @Query("DELETE FROM cached_events WHERE server_id = :serverId AND session_id = :sessionId AND seq >= :fromSeq AND seq < :beforeSeq")
    suspend fun deleteSeqRange(serverId: String, sessionId: String, fromSeq: Long, beforeSeq: Long)

    @Query("DELETE FROM cached_events WHERE server_id = :serverId")
    suspend fun deleteByServer(serverId: String)

    @Query(
        """
        DELETE FROM cached_events
        WHERE server_id = :serverId
          AND session_id NOT IN (SELECT session_id FROM sessions WHERE server_id = :serverId)
        """
    )
    suspend fun deleteOrphanedForServer(serverId: String)

    @Query(
        """
        DELETE FROM cached_events
        WHERE server_id = :serverId
          AND session_id = :sessionId
          AND seq NOT IN (
              SELECT seq FROM cached_events
              WHERE server_id = :serverId AND session_id = :sessionId
              ORDER BY seq DESC
              LIMIT :maxKeep
          )
        """
    )
    suspend fun trimSessionEvents(serverId: String, sessionId: String, maxKeep: Int)
}
