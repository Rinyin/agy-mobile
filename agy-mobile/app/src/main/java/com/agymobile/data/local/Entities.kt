package com.agymobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgyJson
import com.agymobile.model.ContextUsage
import com.agymobile.model.EventEnvelope
import com.agymobile.model.ProjectSummary
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionMetrics
import com.agymobile.model.SessionStatus
import com.agymobile.model.SessionSummary
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Non-secret server metadata table. Bearer tokens are NEVER stored in Room.
 */
@Entity(tableName = "servers")
data class ServerEntity(
    @PrimaryKey
    val id: String,
    val name: String,
    @ColumnInfo(name = "base_url")
    val baseUrl: String,
    @ColumnInfo(name = "is_online")
    val isOnline: Boolean = false,
    @ColumnInfo(name = "last_seen_at")
    val lastSeenAt: Long = 0L,
    @ColumnInfo(name = "last_acked_seq")
    val lastAckedSeq: Long = 0L,
    @ColumnInfo(name = "agy_version")
    val agyVersion: String = "",
    @ColumnInfo(name = "bridge_version")
    val bridgeVersion: String = "",
    @ColumnInfo(name = "auth_status")
    val authStatus: String = "unknown",
    @ColumnInfo(name = "agy_ready")
    val agyReady: Boolean = false,
    @ColumnInfo(name = "active_task_count")
    val activeTaskCount: Int = 0,
    @ColumnInfo(name = "pending_permission_count")
    val pendingPermissionCount: Int = 0,
    @ColumnInfo(name = "created_at")
    val createdAt: Long = 0L,
    @ColumnInfo(name = "last_connected_at", defaultValue = "0")
    val lastConnectedAt: Long = 0L
) {
    fun toDomain(): ServerProfile = ServerProfile(
        id = id,
        name = name,
        baseUrl = baseUrl,
        isOnline = isOnline,
        lastSeenAt = lastSeenAt,
        lastAckedSeq = lastAckedSeq,
        agyVersion = agyVersion,
        bridgeVersion = bridgeVersion,
        authStatus = authStatus,
        agyReady = agyReady,
        activeTaskCount = activeTaskCount,
        pendingPermissionCount = pendingPermissionCount,
        createdAt = createdAt,
        lastConnectedAt = lastConnectedAt
    )

    companion object {
        fun fromDomain(profile: ServerProfile): ServerEntity = ServerEntity(
            id = profile.id,
            name = profile.name,
            baseUrl = profile.baseUrl,
            isOnline = profile.isOnline,
            lastSeenAt = profile.lastSeenAt,
            lastAckedSeq = profile.lastAckedSeq,
            agyVersion = profile.agyVersion,
            bridgeVersion = profile.bridgeVersion,
            authStatus = profile.authStatus,
            agyReady = profile.agyReady,
            activeTaskCount = profile.activeTaskCount,
            pendingPermissionCount = profile.pendingPermissionCount,
            createdAt = profile.createdAt,
            lastConnectedAt = profile.lastConnectedAt
        )
    }
}

@Entity(
    tableName = "projects",
    primaryKeys = ["server_id", "id"]
)
data class ProjectEntity(
    @ColumnInfo(name = "server_id")
    val serverId: String,
    val id: String,
    val name: String,
    val path: String = "",
    @ColumnInfo(name = "git_branch")
    val gitBranch: String = "",
    @ColumnInfo(name = "dirty_count")
    val dirtyCount: Int = 0,
    @ColumnInfo(name = "active_sessions")
    val activeSessions: Int = 0
) {
    fun toDomain(): ProjectSummary = ProjectSummary(
        id = id,
        name = name,
        path = path,
        gitBranch = gitBranch,
        dirtyCount = dirtyCount,
        activeSessions = activeSessions
    )

    companion object {
        fun fromDomain(serverId: String, project: ProjectSummary): ProjectEntity = ProjectEntity(
            serverId = serverId,
            id = project.id,
            name = project.name,
            path = project.path,
            gitBranch = project.gitBranch,
            dirtyCount = project.dirtyCount,
            activeSessions = project.activeSessions
        )
    }
}

@Entity(
    tableName = "sessions",
    primaryKeys = ["server_id", "session_id"],
    indices = [Index(value = ["server_id", "project_id"])]
)
data class SessionEntity(
    @ColumnInfo(name = "server_id")
    val serverId: String,
    @ColumnInfo(name = "session_id")
    val sessionId: String,
    @ColumnInfo(name = "project_id")
    val projectId: String = "",
    val cwd: String = "",
    val pool: String = "standard",
    val title: String = "",
    val status: String = "idle",
    val model: String = "",
    @ColumnInfo(name = "thinking_level")
    val thinkingLevel: String = "",
    val mode: String = "",
    @ColumnInfo(name = "auto_approve_all", defaultValue = "0")
    val autoApproveAll: Boolean = false,
    @ColumnInfo(name = "context_usage_json", defaultValue = "''")
    val contextUsageJson: String = "",
    @ColumnInfo(name = "metrics_json", defaultValue = "''")
    val metricsJson: String = "",
    @ColumnInfo(name = "agent_activity_json", defaultValue = "''")
    val agentActivityJson: String = "",
    @ColumnInfo(name = "subagent_count", defaultValue = "0")
    val subagentCount: Int = 0,
    @ColumnInfo(name = "running_subagent_count", defaultValue = "0")
    val runningSubagentCount: Int = 0,
    @ColumnInfo(name = "has_swarm", defaultValue = "0")
    val hasSwarm: Boolean = false,
    @ColumnInfo(name = "swarm_working_count", defaultValue = "0")
    val swarmWorkingCount: Int = 0,
    @ColumnInfo(name = "swarm_member_count", defaultValue = "0")
    val swarmMemberCount: Int = 0,
    @ColumnInfo(name = "parent_session_id", defaultValue = "''")
    val parentSessionId: String = "",
    @ColumnInfo(name = "branch_from_seq", defaultValue = "0")
    val branchFromSeq: Long = 0L,
    @ColumnInfo(name = "branch_label", defaultValue = "''")
    val branchLabel: String = "",
    @ColumnInfo(name = "pinned", defaultValue = "0")
    val pinned: Boolean = false,
    @ColumnInfo(name = "pinned_at", defaultValue = "''")
    val pinnedAt: String = "",
    @ColumnInfo(name = "archived", defaultValue = "0")
    val archived: Boolean = false,
    @ColumnInfo(name = "archived_at", defaultValue = "''")
    val archivedAt: String = "",
    @ColumnInfo(name = "created_at")
    val createdAt: String = "",
    @ColumnInfo(name = "updated_at")
    val updatedAt: String = ""
) {
    fun toDomain(): SessionSummary {
        val parsedStatus = SessionStatus.fromWire(status)
        val decodedActivity = decodeAgentActivity(agentActivityJson)
            ?.reconciledForSessionStatus(parsedStatus)
        return SessionSummary(
            sessionId = sessionId,
            projectId = projectId,
            cwd = cwd,
            pool = pool,
            title = title,
            status = status,
            model = model,
            thinkingLevel = thinkingLevel,
            mode = mode,
            autoApproveAll = autoApproveAll,
            contextUsage = decodeContextUsage(contextUsageJson),
            metrics = decodeSessionMetrics(metricsJson),
            subagentCount = decodedActivity?.subagents?.size ?: subagentCount,
            runningSubagentCount = if (parsedStatus.isActive) {
                decodedActivity?.runningSubagentCount ?: runningSubagentCount
            } else {
                0
            },
            hasSwarm = decodedActivity?.hasSwarm ?: hasSwarm,
            swarmWorkingCount = if (parsedStatus.isActive) {
                decodedActivity?.swarm?.workingCount ?: swarmWorkingCount
            } else {
                0
            },
            swarmMemberCount = decodedActivity?.swarm?.activeMemberCount ?: swarmMemberCount,
            agentActivity = decodedActivity,
            parentSessionId = parentSessionId,
            branchFromSeq = branchFromSeq,
            branchLabel = branchLabel,
            pinned = pinned,
            pinnedAt = pinnedAt,
            archived = archived,
            archivedAt = archivedAt,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    companion object {
        fun decodeContextUsage(raw: String): ContextUsage? {
            if (raw.isBlank()) return null
            return runCatching {
                AgyJson.decodeFromString(ContextUsage.serializer(), raw)
            }.getOrNull()
        }

        fun encodeContextUsage(usage: ContextUsage?): String {
            if (usage == null) return ""
            return AgyJson.encodeToString(ContextUsage.serializer(), usage)
        }

        fun decodeSessionMetrics(raw: String): SessionMetrics? {
            if (raw.isBlank()) return null
            return runCatching {
                AgyJson.decodeFromString(SessionMetrics.serializer(), raw)
            }.getOrNull()
        }

        fun encodeSessionMetrics(metrics: SessionMetrics?): String {
            if (metrics == null) return ""
            return AgyJson.encodeToString(SessionMetrics.serializer(), metrics)
        }

        fun decodeAgentActivity(raw: String): AgentActivity? {
            if (raw.isBlank()) return null
            return runCatching {
                AgyJson.decodeFromString(AgentActivity.serializer(), raw)
            }.getOrNull()
        }

        fun encodeAgentActivity(activity: AgentActivity?): String {
            if (activity == null) return ""
            return AgyJson.encodeToString(AgentActivity.serializer(), activity)
        }

        fun fromDomain(serverId: String, session: SessionSummary): SessionEntity {
            val parsedStatus = session.parsedStatus
            val act = session.agentActivity?.reconciledForSessionStatus(parsedStatus)
            return SessionEntity(
                serverId = serverId,
                sessionId = session.sessionId,
                projectId = session.projectId,
                cwd = session.cwd,
                pool = session.pool,
                title = session.title,
                status = session.status,
                model = session.model,
                thinkingLevel = session.thinkingLevel,
                mode = session.mode,
                autoApproveAll = session.autoApproveAll,
                contextUsageJson = encodeContextUsage(session.contextUsage),
                metricsJson = encodeSessionMetrics(session.metrics),
                agentActivityJson = encodeAgentActivity(act),
                subagentCount = act?.subagents?.size ?: session.subagentCount,
                runningSubagentCount = if (parsedStatus.isActive) {
                    act?.runningSubagentCount ?: session.runningSubagentCount
                } else {
                    0
                },
                hasSwarm = act?.hasSwarm ?: session.hasSwarm,
                swarmWorkingCount = if (parsedStatus.isActive) {
                    act?.swarm?.workingCount ?: session.swarmWorkingCount
                } else {
                    0
                },
                swarmMemberCount = act?.swarm?.activeMemberCount ?: session.swarmMemberCount,
                parentSessionId = session.parentSessionId,
                branchFromSeq = session.branchFromSeq,
                branchLabel = session.branchLabel,
                pinned = session.pinned,
                pinnedAt = session.pinnedAt,
                archived = session.archived,
                archivedAt = session.archivedAt,
                createdAt = session.createdAt,
                updatedAt = session.updatedAt
            )
        }
    }
}

/**
 * Offline event cache ordered and deduplicated by (server_id, seq).
 */
@Entity(
    tableName = "cached_events",
    primaryKeys = ["server_id", "seq"],
    indices = [Index(value = ["server_id", "session_id", "seq"])]
)
data class CachedEventEntity(
    @ColumnInfo(name = "server_id")
    val serverId: String,
    val seq: Long,
    @ColumnInfo(name = "session_id")
    val sessionId: String,
    val type: String,
    val ts: String,
    @ColumnInfo(name = "payload_json")
    val payloadJson: String
) {
    fun toEnvelope(): EventEnvelope {
        val obj = runCatching {
            AgyJson.decodeFromString(JsonObject.serializer(), payloadJson)
        }.getOrElse { JsonObject(emptyMap()) }
        return EventEnvelope(
            seq = seq,
            ts = ts,
            sessionId = sessionId,
            type = type,
            payload = obj
        )
    }

    companion object {
        const val MAX_CACHED_EVENTS_PER_SESSION = 500
        const val MAX_CACHED_PAYLOAD_BYTES = 512 * 1024

        internal fun safeEncodePayload(
            payload: JsonObject,
            maxBytes: Int = MAX_CACHED_PAYLOAD_BYTES
        ): String {
            val encoded = AgyJson.encodeToString(JsonObject.serializer(), payload)
            val byteLen = encoded.toByteArray(Charsets.UTF_8).size
            if (byteLen <= maxBytes) return encoded
            val marker = buildJsonObject {
                put("truncated", true)
                put("original_bytes", byteLen)
                put("reason", "payload_exceeded_cache_limit")
            }
            return AgyJson.encodeToString(JsonObject.serializer(), marker)
        }

        fun fromEnvelope(serverId: String, envelope: EventEnvelope): CachedEventEntity = CachedEventEntity(
            serverId = serverId,
            seq = envelope.seq,
            sessionId = envelope.sessionId,
            type = envelope.type,
            ts = envelope.ts,
            payloadJson = safeEncodePayload(envelope.payload)
        )
    }
}
