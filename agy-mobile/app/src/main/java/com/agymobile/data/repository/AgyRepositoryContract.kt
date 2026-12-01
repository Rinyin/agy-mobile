package com.agymobile.data.repository

import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.ProjectSummary
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Contract between ViewModel/Service layer and the data/network/storage orchestration layer.
 */
interface AgyRepositoryContract {
    val servers: Flow<List<ServerProfile>>
    val connectionStates: StateFlow<Map<String, ConnectionState>>
    val authBanners: StateFlow<Map<String, String?>>
    val allPendingPermissions: StateFlow<List<PendingPermission>>
    val globalRunningCount: StateFlow<Int>
    val hideLowRiskOnLockscreen: StateFlow<Boolean>

    fun observeProjects(serverId: String): Flow<List<ProjectSummary>>
    fun observeSessions(serverId: String): Flow<List<SessionSummary>>
    fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>>
    fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions>

    suspend fun startMonitoringAllServers()
    suspend fun connectServer(serverId: String)
    suspend fun reconnectServerNow(serverId: String)
    suspend fun refreshServer(serverId: String)

    suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile>
    suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile>
    suspend fun removeServer(serverId: String)

    suspend fun createSession(
        serverId: String,
        projectId: String,
        sandbox: Boolean,
        title: String?
    ): Result<SessionSummary>

    suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions>
    suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit>
    suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit>

    suspend fun updateSessionConfig(
        serverId: String,
        sessionId: String,
        model: String?,
        thinkingLevel: String?,
        mode: String?
    ): Result<SessionConfigOptions>

    suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment>

    suspend fun uploadAttachment(
        serverId: String,
        sessionId: String,
        attachment: PendingAttachment
    ): Result<AttachmentUploadResult>

    suspend fun sendPrompt(
        serverId: String,
        sessionId: String,
        text: String,
        attachmentIds: List<String>
    ): Result<String>

    suspend fun cancelTurn(serverId: String, sessionId: String): Result<Unit>

    suspend fun respondPermission(
        serverId: String,
        reqId: String,
        optionId: String,
        source: String = "app"
    ): Result<RespondPermissionResponse>

    suspend fun fetchProjectTree(serverId: String, projectId: String, path: String): Result<FileTreeResponse>
    suspend fun fetchProjectFile(serverId: String, projectId: String, path: String): Result<FileContentResponse>
    suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse>
    suspend fun fetchGitDiff(
        serverId: String,
        projectId: String,
        path: String?,
        staged: Boolean
    ): Result<GitDiffResponse>

    suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int = 30): Result<GitLogResponse>

    fun setHideLowRiskOnLockscreen(hide: Boolean)
}
