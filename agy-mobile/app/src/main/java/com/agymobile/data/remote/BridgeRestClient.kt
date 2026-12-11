package com.agymobile.data.remote

import com.agymobile.model.ActivateSessionRequest
import com.agymobile.model.ActivateSessionResponse
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AgyJson
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.ApiErrorEnvelope
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeApiException
import com.agymobile.model.BridgeOptionalResult
import com.agymobile.model.BtwRequest
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionRequest
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.CheckpointDiffResponse
import com.agymobile.model.CheckpointListResponse
import com.agymobile.model.CheckpointRestoreResponse
import com.agymobile.model.CreateProjectRequest
import com.agymobile.model.CreateProjectResponse
import com.agymobile.model.CreateSessionRequest
import com.agymobile.model.CreateSessionResponse
import com.agymobile.model.CreateWorktreeRequest
import com.agymobile.model.CreateWorktreeResponse
import com.agymobile.model.DeleteProjectResponse
import com.agymobile.model.DiagnosticsSnapshot
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventsListResponse
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionRequest
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitBranchesResponse
import com.agymobile.model.GitCheckoutRequest
import com.agymobile.model.GitCheckoutResponse
import com.agymobile.model.GitCommitRequest
import com.agymobile.model.GitCommitResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitDiscardRequest
import com.agymobile.model.GitDiscardResponse
import com.agymobile.model.GitLogEntry
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitPathsRequest
import com.agymobile.model.GitPathsStatusResponse
import com.agymobile.model.GitShowResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.InstallPluginRequest
import com.agymobile.model.MarkSessionReadRequest
import com.agymobile.model.MarkSessionReadResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PairingInfoResponse
import com.agymobile.model.PairingRotateResponse
import com.agymobile.model.PatchSessionConfigRequest
import com.agymobile.model.PatchSessionMetaRequest
import com.agymobile.model.PatchSessionMetaResponse
import com.agymobile.model.PendingPermission
import com.agymobile.model.PendingPermissionWire
import com.agymobile.model.PendingPermissionsResponse
import com.agymobile.model.PluginListResponse
import com.agymobile.model.PrewarmSessionRequest
import com.agymobile.model.PrewarmSessionResponse
import com.agymobile.model.ProjectFilesResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.model.ProjectsListResponse
import com.agymobile.model.PromptMode
import com.agymobile.model.PromptRequest
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.ReloadProxyRequest
import com.agymobile.model.RespondPermissionRequest
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.RewindSessionRequest
import com.agymobile.model.RewindSessionResponse
import com.agymobile.model.ServerInfo
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionCommandsResponse
import com.agymobile.model.SessionExportResponse
import com.agymobile.model.SessionSearchResponse
import com.agymobile.model.SessionSummary
import com.agymobile.model.SessionsListResponse
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.model.WorktreesListResponse
import com.agymobile.model.isUnsupportedEndpoint
import com.agymobile.state.PROJECT_FILTER_NONE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

data class DownloadedAttachment(
    val file: File,
    val mimeType: String,
    val sizeBytes: Long
)

sealed interface ProjectFilesFetchResult {
    data class Success(val response: ProjectFilesResponse) : ProjectFilesFetchResult
    data class Unsupported(val httpStatus: Int) : ProjectFilesFetchResult
}

/**
 * OkHttp 4 + Kotlinx Serialization REST client covering every endpoint in DESIGN_SPEC Section 4.2.
 * All requests carry `Authorization: Bearer <token>` and explicit timeouts.
 */
class BridgeRestClient(
    baseClient: OkHttpClient = defaultHttpClient()
) {
    /**
     * Direct-connect base client guaranteed to bypass Android Wi-Fi / system HTTP proxies
     * so LAN and Tailscale remote-control traffic always connects directly.
     */
    internal val directBaseClient: OkHttpClient = baseClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .build()

    internal val client: OkHttpClient = directBaseClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    internal val uploadClient: OkHttpClient = directBaseClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .callTimeout(130, TimeUnit.SECONDS)
        .build()

    internal val ecosystemClient: OkHttpClient = directBaseClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(65, TimeUnit.SECONDS)
        .build()

    suspend fun getInfo(baseUrl: String, token: String): ServerInfo {
        val url = buildUrl(baseUrl, "api", "v1", "info")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return AgyJson.decodeFromString(ServerInfo.serializer(), body)
    }

    suspend fun getQuota(
        baseUrl: String,
        token: String,
        refresh: Boolean = false
    ): QuotaSnapshot {
        val url = buildUrl(baseUrl, "api", "v1", "quota") {
            if (refresh) {
                addQueryParameter("refresh", "true")
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return AgyJson.decodeFromString(QuotaSnapshot.serializer(), body)
    }

    suspend fun listProjects(baseUrl: String, token: String): List<ProjectSummary> {
        val url = buildUrl(baseUrl, "api", "v1", "projects")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        return if (trimmed.startsWith("[")) {
            AgyJson.decodeFromString(ListSerializer(ProjectSummary.serializer()), trimmed)
        } else {
            AgyJson.decodeFromString(ProjectsListResponse.serializer(), trimmed).projects
        }
    }

    suspend fun createProject(
        baseUrl: String,
        token: String,
        request: CreateProjectRequest
    ): ProjectSummary {
        val url = buildUrl(baseUrl, "api", "v1", "projects")
        val payload = AgyJson.encodeToString(
            CreateProjectRequest.serializer(),
            request.copy(
                path = request.path.trim(),
                name = request.name.trim(),
                id = request.id.trim()
            )
        )
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return AgyJson.decodeFromString(CreateProjectResponse.serializer(), body).project
    }

    suspend fun deleteProject(
        baseUrl: String,
        token: String,
        projectId: String
    ): DeleteProjectResponse {
        val cleanId = projectId.trim()
        require(cleanId.isNotEmpty()) { "项目 ID 不能为空" }
        val url = buildUrl(baseUrl, "api", "v1", "projects", cleanId)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .delete()
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            DeleteProjectResponse(deleted = true, id = cleanId)
        } else {
            AgyJson.decodeFromString(DeleteProjectResponse.serializer(), body)
        }
    }

    suspend fun getPairingInfo(
        baseUrl: String,
        token: String
    ): BridgeOptionalResult<PairingInfoResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "pairing")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        if (body.isBlank()) {
            PairingInfoResponse()
        } else {
            AgyJson.decodeFromString(PairingInfoResponse.serializer(), body)
        }
    }

    suspend fun rotatePairingToken(
        baseUrl: String,
        token: String
    ): BridgeOptionalResult<PairingRotateResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "pairing", "rotate")
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        AgyJson.decodeFromString(PairingRotateResponse.serializer(), body)
    }

    suspend fun listSessions(
        baseUrl: String,
        token: String,
        projectId: String? = null
    ): List<SessionSummary> {
        val url = buildUrl(baseUrl, "api", "v1", "sessions") {
            if (!projectId.isNullOrBlank()) {
                addQueryParameter("project_id", projectId)
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        return if (trimmed.startsWith("[")) {
            AgyJson.decodeFromString(ListSerializer(SessionSummary.serializer()), trimmed)
        } else {
            AgyJson.decodeFromString(SessionsListResponse.serializer(), trimmed).sessions
        }
    }

    suspend fun searchSessions(
        baseUrl: String,
        token: String,
        query: String,
        limit: Int = 20,
        includeArchived: Boolean = false
    ): BridgeOptionalResult<SessionSearchResponse> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return BridgeOptionalResult.Success(SessionSearchResponse())
        }
        return executeOptional {
            val url = buildUrl(baseUrl, "api", "v1", "sessions", "search") {
                addQueryParameter("q", trimmed)
                addQueryParameter("limit", limit.coerceIn(1, 50).toString())
                addQueryParameter("include_archived", includeArchived.toString())
            }
            val body = executeJsonRequest(
                Request.Builder().url(url).get().bearer(token).build()
            )
            if (body.isBlank()) {
                SessionSearchResponse(query = trimmed)
            } else {
                AgyJson.decodeFromString(SessionSearchResponse.serializer(), body)
            }
        }
    }

    suspend fun createSession(
        baseUrl: String,
        token: String,
        request: CreateSessionRequest
    ): CreateSessionResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions")
        val normalizedRequest = request.copy(
            projectId = normalizeSessionProjectId(request.projectId),
            model = request.model?.trim()?.ifBlank { null },
            thinkingLevel = request.thinkingLevel?.trim()?.ifBlank { null },
            worktreePath = request.worktreePath?.trim()?.ifBlank { null }
        )
        val payload = AgyJson.encodeToString(CreateSessionRequest.serializer(), normalizedRequest)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return AgyJson.decodeFromString(CreateSessionResponse.serializer(), body)
    }

    /**
     * Sends a silent, fire-and-forget hint to `POST /api/v1/sessions/prewarm` reusing the
     * direct `Proxy.NO_PROXY` client. Returns `true` on 2xx and transient failures so only
     * HTTP 404/405 (`false`) permanently marks a legacy server unsupported for the session.
     */
    suspend fun prewarmSession(
        baseUrl: String,
        token: String,
        projectId: String,
        sandbox: Boolean = false
    ): Boolean = prewarmSessionWithResult(
        baseUrl = baseUrl,
        token = token,
        projectId = projectId,
        sandbox = sandbox
    ).supported

    /**
     * Same best-effort warm-pool hint as [prewarmSession], additionally parsing the optional
     * top-level `available_commands` array when returned by newer `agy-bridge` versions.
     */
    internal suspend fun prewarmSessionWithResult(
        baseUrl: String,
        token: String,
        projectId: String,
        sandbox: Boolean = false
    ): PrewarmSessionResult {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", "prewarm")
        val payload = AgyJson.encodeToString(
            PrewarmSessionRequest.serializer(),
            PrewarmSessionRequest(
                projectId = normalizeSessionProjectId(projectId),
                sandbox = sandbox
            )
        )
        return try {
            val body = executeJsonRequest(
                Request.Builder()
                    .url(url)
                    .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                    .bearer(token)
                    .build()
            )
            PrewarmSessionResult(
                supported = true,
                availableCommands = parsePrewarmAvailableCommands(body)
            )
        } catch (e: BridgeApiException) {
            PrewarmSessionResult(supported = e.httpStatus != 404 && e.httpStatus != 405)
        } catch (ignored: IOException) {
            PrewarmSessionResult(supported = true)
        }
    }

    suspend fun activateSession(
        baseUrl: String,
        token: String,
        sessionId: String,
        parentSessionId: String? = null,
        title: String? = null,
        role: String? = null
    ): ActivateSessionResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "activate")
        val payload = if (!parentSessionId.isNullOrBlank() || !title.isNullOrBlank() || !role.isNullOrBlank()) {
            AgyJson.encodeToString(
                ActivateSessionRequest.serializer(),
                ActivateSessionRequest(
                    parentSessionId = parentSessionId?.takeIf { it.isNotBlank() },
                    title = title?.takeIf { it.isNotBlank() },
                    role = role?.takeIf { it.isNotBlank() }
                )
            )
        } else {
            "{}"
        }
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            ActivateSessionResponse(sessionId = sessionId)
        } else {
            AgyJson.decodeFromString(ActivateSessionResponse.serializer(), body)
        }
    }

    suspend fun deleteSession(
        baseUrl: String,
        token: String,
        sessionId: String
    ) {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .delete()
                .bearer(token)
                .build()
        )
    }

    suspend fun patchSessionMeta(
        baseUrl: String,
        token: String,
        sessionId: String,
        request: PatchSessionMetaRequest
    ): SessionSummary {
        require(request.title != null || request.pinned != null || request.archived != null) {
            "至少需要修改一项会话属性"
        }
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId)
        val payload = AgyJson.encodeToString(PatchSessionMetaRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .patch(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        val trimmed = body.trim()
        val envelopeSession = runCatching {
            AgyJson.decodeFromString(PatchSessionMetaResponse.serializer(), trimmed).session
        }.getOrNull()
        return envelopeSession ?: AgyJson.decodeFromString(SessionSummary.serializer(), trimmed)
    }

    suspend fun getSessionEvents(
        baseUrl: String,
        token: String,
        sessionId: String,
        afterSeq: Long = 0L,
        limit: Int = 200
    ): EventsListResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "events") {
            addQueryParameter("after_seq", afterSeq.toString())
            addQueryParameter("limit", limit.toString())
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        return if (trimmed.startsWith("[")) {
            val events = AgyJson.decodeFromString(ListSerializer(EventEnvelope.serializer()), trimmed)
            EventsListResponse(events = events, latestSeq = events.maxOfOrNull { it.seq } ?: afterSeq)
        } else {
            AgyJson.decodeFromString(EventsListResponse.serializer(), trimmed)
        }
    }

    suspend fun sendPrompt(
        baseUrl: String,
        token: String,
        sessionId: String,
        request: PromptRequest
    ): PromptResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "prompt")
        val payload = AgyJson.encodeToString(PromptRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            PromptResponse(accepted = true)
        } else {
            AgyJson.decodeFromString(PromptResponse.serializer(), body)
        }
    }

    suspend fun sendPrompt(
        baseUrl: String,
        token: String,
        sessionId: String,
        text: String,
        attachmentIds: List<String> = emptyList(),
        mode: String = PromptMode.AUTO
    ): PromptResponse = sendPrompt(
        baseUrl = baseUrl,
        token = token,
        sessionId = sessionId,
        request = PromptRequest(text = text, attachmentIds = attachmentIds, mode = mode)
    )

    suspend fun cancelQueuedPrompt(
        baseUrl: String,
        token: String,
        sessionId: String,
        queueId: String
    ) {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "queue", queueId)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .delete()
                .bearer(token)
                .build()
        )
    }

    suspend fun sendQueuedPromptNow(
        baseUrl: String,
        token: String,
        sessionId: String,
        queueId: String
    ): PromptResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "queue", queueId, "send")
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            PromptResponse(accepted = true)
        } else {
            AgyJson.decodeFromString(PromptResponse.serializer(), body)
        }
    }

    suspend fun getSessionActivity(
        baseUrl: String,
        token: String,
        sessionId: String
    ): SessionActivityResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "activity")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return if (body.isBlank()) {
            SessionActivityResponse()
        } else {
            AgyJson.decodeFromString(SessionActivityResponse.serializer(), body)
        }
    }

    suspend fun cancelTurn(
        baseUrl: String,
        token: String,
        sessionId: String,
        request: CancelSessionRequest? = null
    ): CancelSessionResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "cancel")
        val payload = if (request != null) {
            AgyJson.encodeToString(CancelSessionRequest.serializer(), request)
        } else {
            "{}"
        }
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            CancelSessionResponse(cancelled = true)
        } else {
            runCatching {
                AgyJson.decodeFromString(CancelSessionResponse.serializer(), body)
            }.getOrDefault(CancelSessionResponse(cancelled = true))
        }
    }

    suspend fun rewindSession(
        baseUrl: String,
        token: String,
        sessionId: String,
        request: RewindSessionRequest
    ): RewindSessionResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "rewind")
        val payload = AgyJson.encodeToString(RewindSessionRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
        return if (body.isBlank()) {
            RewindSessionResponse(rewoundToSeq = request.targetSeq)
        } else {
            AgyJson.decodeFromString(RewindSessionResponse.serializer(), body)
        }
    }

    suspend fun forkSession(
        baseUrl: String,
        token: String,
        sessionId: String,
        request: ForkSessionRequest = ForkSessionRequest()
    ): ForkSessionResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "fork")
        val payload = AgyJson.encodeToString(ForkSessionRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
        return AgyJson.decodeFromString(ForkSessionResponse.serializer(), body)
    }

    suspend fun listSessionBranches(
        baseUrl: String,
        token: String,
        sessionId: String
    ): SessionBranchesResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "branches")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return if (body.isBlank()) {
            SessionBranchesResponse(rootSessionId = sessionId, currentSessionId = sessionId)
        } else {
            AgyJson.decodeFromString(SessionBranchesResponse.serializer(), body)
        }
    }

    suspend fun askSessionBtw(
        baseUrl: String,
        token: String,
        sessionId: String,
        question: String
    ): BtwResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "btw")
        val payload = AgyJson.encodeToString(BtwRequest.serializer(), BtwRequest(question = question))
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build(),
            httpClient = uploadClient
        )
        return AgyJson.decodeFromString(BtwResponse.serializer(), body)
    }

    suspend fun patchSessionConfig(
        baseUrl: String,
        token: String,
        sessionId: String,
        request: PatchSessionConfigRequest
    ): ActivateSessionResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "config")
        val payload = AgyJson.encodeToString(PatchSessionConfigRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .patch(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            ActivateSessionResponse(sessionId = sessionId)
        } else {
            AgyJson.decodeFromString(ActivateSessionResponse.serializer(), body)
        }
    }

    suspend fun uploadAttachment(
        baseUrl: String,
        token: String,
        sessionId: String,
        filename: String,
        mimeType: String,
        bytes: ByteArray
    ): AttachmentUploadResult {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "attachments")
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                name = "file",
                filename = filename.ifBlank { "attachment.bin" },
                body = bytes.toRequestBody(mediaType)
            )
            .build()
        val request = Request.Builder()
            .url(url)
            .post(multipart)
            .bearer(token)
            .build()
        val body = executeJsonRequest(request, httpClient = uploadClient)
        return AgyJson.decodeFromString(AttachmentUploadResult.serializer(), body)
    }

    fun buildAttachmentUrl(
        baseUrl: String,
        sessionId: String,
        attachmentId: String
    ): String = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "attachments", attachmentId).toString()

    suspend fun downloadAttachment(
        baseUrl: String,
        token: String,
        sessionId: String,
        attachmentId: String,
        destFile: File,
        maxBytes: Long = MAX_DOWNLOAD_BYTES
    ): DownloadedAttachment = withContext(Dispatchers.IO) {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "attachments", attachmentId)
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $token")
            .header("Accept", "*/*")
            .build()

        val response = try {
            uploadClient.newCall(request).execute()
        } catch (e: IOException) {
            throw IOException("网络连接失败：${e.message}", e)
        }

        response.use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw parseApiError(resp.code, errBody)
            }
            val respBody = resp.body ?: throw IOException("服务端返回空附件内容")
            val contentLength = respBody.contentLength()
            if (contentLength > maxBytes) {
                throw IOException("附件超过下载预览大小限制 (${maxBytes / (1024 * 1024)} MB)")
            }
            val rawMime = resp.header("Content-Type")
                ?.substringBefore(';')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "application/octet-stream"

            destFile.parentFile?.mkdirs()
            val tempFile = File(destFile.parentFile, "${destFile.name}.${UUID.randomUUID().toString().take(8)}.tmp")
            var written = 0L
            try {
                respBody.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            written += read
                            if (written > maxBytes) {
                                throw IOException("附件超过下载预览大小限制 (${maxBytes / (1024 * 1024)} MB)")
                            }
                            output.write(buffer, 0, read)
                        }
                        output.flush()
                    }
                }
                if (destFile.exists()) {
                    destFile.delete()
                }
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
            } catch (t: Throwable) {
                tempFile.delete()
                throw t
            }

            DownloadedAttachment(
                file = destFile,
                mimeType = rawMime,
                sizeBytes = written
            )
        }
    }

    suspend fun getPendingPermissions(
        baseUrl: String,
        token: String,
        serverId: String
    ): List<PendingPermission> {
        val url = buildUrl(baseUrl, "api", "v1", "permissions", "pending")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        val wireList = if (trimmed.startsWith("[")) {
            AgyJson.decodeFromString(ListSerializer(PendingPermissionWire.serializer()), trimmed)
        } else {
            AgyJson.decodeFromString(PendingPermissionsResponse.serializer(), trimmed).permissions
        }
        return wireList.map { it.toDomain(serverId = serverId) }
    }

    suspend fun respondPermission(
        baseUrl: String,
        token: String,
        reqId: String,
        optionId: String,
        source: String = "app"
    ): RespondPermissionResponse {
        val url = buildUrl(baseUrl, "api", "v1", "permissions", reqId, "respond")
        val payload = AgyJson.encodeToString(
            RespondPermissionRequest.serializer(),
            RespondPermissionRequest(optionId = optionId, source = source)
        )
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            RespondPermissionResponse(reqId = reqId, status = "resolved", decisionOptionId = optionId, resolvedBy = source)
        } else {
            AgyJson.decodeFromString(RespondPermissionResponse.serializer(), body)
        }
    }

    suspend fun getProjectTree(
        baseUrl: String,
        token: String,
        projectId: String,
        path: String = ""
    ): FileTreeResponse {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "tree") {
            addQueryParameter("path", path)
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        return if (trimmed.startsWith("[")) {
            val entries = AgyJson.decodeFromString(
                ListSerializer(com.agymobile.model.FileTreeEntry.serializer()),
                trimmed
            )
            FileTreeResponse(projectId = projectId, path = path, entries = entries)
        } else {
            AgyJson.decodeFromString(FileTreeResponse.serializer(), trimmed)
        }
    }

    suspend fun listProjectFiles(
        baseUrl: String,
        token: String,
        projectId: String,
        path: String = "",
        query: String = "",
        limit: Int = 200
    ): ProjectFilesFetchResult {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "files") {
            addQueryParameter("path", path)
            addQueryParameter("q", query)
            addQueryParameter("limit", limit.coerceIn(1, 2000).toString())
        }
        val body = try {
            executeJsonRequest(
                Request.Builder().url(url).get().bearer(token).build()
            )
        } catch (e: BridgeApiException) {
            if (e.httpStatus == 404 || e.httpStatus == 405) {
                return ProjectFilesFetchResult.Unsupported(e.httpStatus)
            }
            throw e
        }
        val trimmed = body.trim()
        val parsed = if (trimmed.isEmpty()) {
            ProjectFilesResponse(projectId = projectId, path = path)
        } else {
            AgyJson.decodeFromString(ProjectFilesResponse.serializer(), trimmed)
        }
        return ProjectFilesFetchResult.Success(parsed)
    }

    suspend fun getProjectFile(
        baseUrl: String,
        token: String,
        projectId: String,
        path: String
    ): FileContentResponse {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "file") {
            addQueryParameter("path", path)
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return AgyJson.decodeFromString(FileContentResponse.serializer(), body)
    }

    suspend fun getGitStatus(
        baseUrl: String,
        token: String,
        projectId: String,
        worktreePath: String? = null
    ): GitStatusResponse {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "status") {
            worktreePath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("worktree_path", it)
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return AgyJson.decodeFromString(GitStatusResponse.serializer(), body)
    }

    suspend fun getGitDiff(
        baseUrl: String,
        token: String,
        projectId: String,
        path: String? = null,
        staged: Boolean = false,
        worktreePath: String? = null
    ): GitDiffResponse {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "diff") {
            addQueryParameter("path", path.orEmpty())
            addQueryParameter("staged", staged.toString())
            worktreePath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("worktree_path", it)
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        return if (trimmed.startsWith("{")) {
            AgyJson.decodeFromString(GitDiffResponse.serializer(), trimmed)
        } else {
            GitDiffResponse(path = path.orEmpty(), staged = staged, unifiedDiff = body)
        }
    }

    suspend fun getGitLog(
        baseUrl: String,
        token: String,
        projectId: String,
        limit: Int = 30,
        worktreePath: String? = null
    ): GitLogResponse {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "log") {
            addQueryParameter("limit", limit.toString())
            worktreePath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("worktree_path", it)
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        return if (trimmed.startsWith("[")) {
            val entries = AgyJson.decodeFromString(ListSerializer(GitLogEntry.serializer()), trimmed)
            GitLogResponse(entries = entries)
        } else {
            AgyJson.decodeFromString(GitLogResponse.serializer(), trimmed)
        }
    }

    suspend fun getGitShow(
        baseUrl: String,
        token: String,
        projectId: String,
        hash: String,
        worktreePath: String? = null
    ): BridgeOptionalResult<GitShowResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "show") {
            addQueryParameter("hash", hash.trim())
            worktreePath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("worktree_path", it)
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        AgyJson.decodeFromString(GitShowResponse.serializer(), body)
    }

    suspend fun listGitBranches(
        baseUrl: String,
        token: String,
        projectId: String,
        worktreePath: String? = null
    ): BridgeOptionalResult<GitBranchesResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "branches") {
            worktreePath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("worktree_path", it)
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        if (body.isBlank()) GitBranchesResponse() else AgyJson.decodeFromString(GitBranchesResponse.serializer(), body)
    }

    suspend fun checkoutGitBranch(
        baseUrl: String,
        token: String,
        projectId: String,
        request: GitCheckoutRequest
    ): BridgeOptionalResult<GitCheckoutResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "checkout")
        val payload = AgyJson.encodeToString(GitCheckoutRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        if (body.isBlank()) GitCheckoutResponse(branch = request.branch) else AgyJson.decodeFromString(GitCheckoutResponse.serializer(), body)
    }

    suspend fun stageGitFiles(
        baseUrl: String,
        token: String,
        projectId: String,
        request: GitPathsRequest
    ): BridgeOptionalResult<GitPathsStatusResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "stage")
        val payload = AgyJson.encodeToString(GitPathsRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        if (body.isBlank()) GitPathsStatusResponse() else AgyJson.decodeFromString(GitPathsStatusResponse.serializer(), body)
    }

    suspend fun unstageGitFiles(
        baseUrl: String,
        token: String,
        projectId: String,
        request: GitPathsRequest
    ): BridgeOptionalResult<GitPathsStatusResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "unstage")
        val payload = AgyJson.encodeToString(GitPathsRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        if (body.isBlank()) GitPathsStatusResponse() else AgyJson.decodeFromString(GitPathsStatusResponse.serializer(), body)
    }

    suspend fun discardGitFiles(
        baseUrl: String,
        token: String,
        projectId: String,
        request: GitDiscardRequest
    ): BridgeOptionalResult<GitDiscardResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "discard")
        val payload = AgyJson.encodeToString(GitDiscardRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        if (body.isBlank()) GitDiscardResponse() else AgyJson.decodeFromString(GitDiscardResponse.serializer(), body)
    }

    suspend fun commitGitChanges(
        baseUrl: String,
        token: String,
        projectId: String,
        request: GitCommitRequest
    ): BridgeOptionalResult<GitCommitResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "git", "commit")
        val payload = AgyJson.encodeToString(GitCommitRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        if (body.isBlank()) GitCommitResponse() else AgyJson.decodeFromString(GitCommitResponse.serializer(), body)
    }

    suspend fun listCheckpoints(
        baseUrl: String,
        token: String,
        sessionId: String
    ): BridgeOptionalResult<CheckpointListResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "checkpoints")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        if (body.isBlank()) CheckpointListResponse(sessionId = sessionId) else AgyJson.decodeFromString(CheckpointListResponse.serializer(), body)
    }

    suspend fun getCheckpointDiff(
        baseUrl: String,
        token: String,
        sessionId: String,
        turnId: String,
        path: String? = null
    ): BridgeOptionalResult<CheckpointDiffResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "checkpoints", turnId, "diff") {
            path?.trim()?.takeIf { it.isNotEmpty() }?.let {
                addQueryParameter("path", it)
            }
        }
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        AgyJson.decodeFromString(CheckpointDiffResponse.serializer(), body)
    }

    suspend fun restoreCheckpoint(
        baseUrl: String,
        token: String,
        sessionId: String,
        turnId: String
    ): BridgeOptionalResult<CheckpointRestoreResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "checkpoints", turnId, "restore")
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        if (body.isBlank()) CheckpointRestoreResponse(restoredTurnId = turnId) else AgyJson.decodeFromString(CheckpointRestoreResponse.serializer(), body)
    }

    // -------------------------------------------------------------------------
    // System Proxy Management (`/api/v1/system/proxy`)
    // -------------------------------------------------------------------------

    suspend fun getProxyStatus(baseUrl: String, token: String): ProxyStatus {
        val url = buildUrl(baseUrl, "api", "v1", "system", "proxy")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return ProxyStatus.decodeFlexible(body)
    }

    suspend fun updateProxy(
        baseUrl: String,
        token: String,
        request: UpdateProxyRequest
    ): ProxyStatus {
        val url = buildUrl(baseUrl, "api", "v1", "system", "proxy")
        val payload = AgyJson.encodeToString(UpdateProxyRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .put(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return ProxyStatus.decodeFlexible(body)
    }

    suspend fun reloadProxy(
        baseUrl: String,
        token: String,
        request: ReloadProxyRequest = ReloadProxyRequest()
    ): ProxyStatus {
        val url = buildUrl(baseUrl, "api", "v1", "system", "proxy", "reload")
        val payload = AgyJson.encodeToString(ReloadProxyRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return ProxyStatus.decodeFlexible(body)
    }

    // -------------------------------------------------------------------------
    // System Permissions (`/api/v1/system/permissions`)
    // -------------------------------------------------------------------------

    suspend fun getSystemPermissions(baseUrl: String, token: String): SystemPermissionsStatus {
        val url = buildUrl(baseUrl, "api", "v1", "system", "permissions")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        return if (body.isBlank()) {
            SystemPermissionsStatus()
        } else {
            AgyJson.decodeFromString(SystemPermissionsStatus.serializer(), body)
        }
    }

    suspend fun updateSystemPermissions(
        baseUrl: String,
        token: String,
        autoApproveAll: Boolean
    ): SystemPermissionsStatus {
        val url = buildUrl(baseUrl, "api", "v1", "system", "permissions")
        val payload = AgyJson.encodeToString(
            SystemPermissionsStatus.serializer(),
            SystemPermissionsStatus(autoApproveAll = autoApproveAll)
        )
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .put(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        return if (body.isBlank()) {
            SystemPermissionsStatus(autoApproveAll = autoApproveAll)
        } else {
            AgyJson.decodeFromString(SystemPermissionsStatus.serializer(), body)
        }
    }

    // -------------------------------------------------------------------------
    // Session Slash Commands (`/api/v1/sessions/{id}/commands`)
    // -------------------------------------------------------------------------

    suspend fun getSessionCommands(
        baseUrl: String,
        token: String,
        sessionId: String
    ): SessionCommandsResponse {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "commands")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        val trimmed = body.trim()
        return when {
            trimmed.isEmpty() -> SessionCommandsResponse()
            trimmed.startsWith("[") -> {
                val items = AgyJson.decodeFromString(ListSerializer(SlashCommandItem.serializer()), trimmed)
                SessionCommandsResponse(commands = items)
            }
            else -> AgyJson.decodeFromString(SessionCommandsResponse.serializer(), trimmed)
        }
    }

    // -------------------------------------------------------------------------
    // Official Antigravity Ecosystem (`/api/v1/ecosystem/*`)
    // -------------------------------------------------------------------------

    suspend fun listMcpServers(baseUrl: String, token: String): McpListResponse {
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "mcp")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build(),
            httpClient = ecosystemClient
        )
        return if (body.isBlank()) {
            McpListResponse()
        } else {
            AgyJson.decodeFromString(McpListResponse.serializer(), body)
        }
    }

    suspend fun addMcpServer(
        baseUrl: String,
        token: String,
        request: AddMcpServerRequest
    ) {
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "mcp")
        val payload = AgyJson.encodeToString(AddMcpServerRequest.serializer(), request)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
    }

    suspend fun setMcpServerEnabled(
        baseUrl: String,
        token: String,
        name: String,
        enabled: Boolean
    ) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "MCP 服务器名称不能为空" }
        val action = if (enabled) "enable" else "disable"
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "mcp", cleanName, action)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
    }

    suspend fun removeMcpServer(
        baseUrl: String,
        token: String,
        name: String
    ) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "MCP 服务器名称不能为空" }
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "mcp", cleanName)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .delete()
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
    }

    suspend fun listPlugins(baseUrl: String, token: String): PluginListResponse {
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "plugins")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build(),
            httpClient = ecosystemClient
        )
        return if (body.isBlank()) {
            PluginListResponse()
        } else {
            AgyJson.decodeFromString(PluginListResponse.serializer(), body)
        }
    }

    suspend fun installPlugin(
        baseUrl: String,
        token: String,
        request: InstallPluginRequest
    ) {
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "plugins", "install")
        val payload = AgyJson.encodeToString(InstallPluginRequest.serializer(), request)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
    }

    suspend fun setPluginEnabled(
        baseUrl: String,
        token: String,
        name: String,
        enabled: Boolean
    ) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "插件名称不能为空" }
        val action = if (enabled) "enable" else "disable"
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "plugins", cleanName, action)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
    }

    suspend fun uninstallPlugin(
        baseUrl: String,
        token: String,
        name: String
    ) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty()) { "插件名称不能为空" }
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "plugins", cleanName)
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .delete()
                .bearer(token)
                .build(),
            httpClient = ecosystemClient
        )
    }

    suspend fun listAgents(baseUrl: String, token: String): AgentListResponse {
        val url = buildUrl(baseUrl, "api", "v1", "ecosystem", "agents")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build(),
            httpClient = ecosystemClient
        )
        return if (body.isBlank()) {
            AgentListResponse()
        } else {
            AgyJson.decodeFromString(AgentListResponse.serializer(), body)
        }
    }

    // -------------------------------------------------------------------------
    // Wave 1 Additive Read Cursor, Export, Diagnostics & Git Worktrees
    // -------------------------------------------------------------------------

    suspend fun markSessionRead(
        baseUrl: String,
        token: String,
        sessionId: String,
        seq: Long? = null
    ): BridgeOptionalResult<MarkSessionReadResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "read")
        val payload = AgyJson.encodeToString(
            MarkSessionReadRequest.serializer(),
            MarkSessionReadRequest(seq = seq?.takeIf { it > 0L })
        )
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        if (body.isBlank()) {
            MarkSessionReadResponse(sessionId = sessionId, lastReadSeq = seq ?: 0L)
        } else {
            AgyJson.decodeFromString(MarkSessionReadResponse.serializer(), body)
        }
    }

    suspend fun exportSession(
        baseUrl: String,
        token: String,
        sessionId: String,
        format: String = "markdown"
    ): BridgeOptionalResult<SessionExportResponse> = executeOptional {
        val normalizedFormat = format.trim().lowercase().ifBlank { "markdown" }
        val url = buildUrl(baseUrl, "api", "v1", "sessions", sessionId, "export") {
            addQueryParameter("format", normalizedFormat)
        }
        val accept = if (normalizedFormat == "json") {
            "application/json"
        } else {
            "text/markdown, text/plain, */*"
        }
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $token")
            .header("Accept", accept)
            .build()
        withContext(Dispatchers.IO) {
            val response = try {
                client.newCall(request).execute()
            } catch (e: IOException) {
                throw IOException("网络连接失败：${e.message}", e)
            }
            response.use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw parseApiError(resp.code, rawBody)
                }
                val disposition = resp.header("Content-Disposition").orEmpty()
                val filename = Regex("""filename="?([^";]+)"?""", RegexOption.IGNORE_CASE)
                    .find(disposition)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.trim()
                    .orEmpty()
                SessionExportResponse(
                    sessionId = sessionId,
                    format = normalizedFormat,
                    content = rawBody,
                    contentType = resp.header("Content-Type").orEmpty(),
                    filename = filename
                )
            }
        }
    }

    suspend fun getDiagnostics(
        baseUrl: String,
        token: String
    ): BridgeOptionalResult<DiagnosticsSnapshot> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "diagnostics")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        if (body.isBlank()) {
            DiagnosticsSnapshot()
        } else {
            AgyJson.decodeFromString(DiagnosticsSnapshot.serializer(), body)
        }
    }

    suspend fun listWorktrees(
        baseUrl: String,
        token: String,
        projectId: String
    ): BridgeOptionalResult<WorktreesListResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "worktrees")
        val body = executeJsonRequest(
            Request.Builder().url(url).get().bearer(token).build()
        )
        if (body.isBlank()) {
            WorktreesListResponse(projectId = projectId)
        } else {
            AgyJson.decodeFromString(WorktreesListResponse.serializer(), body)
        }
    }

    suspend fun createWorktree(
        baseUrl: String,
        token: String,
        projectId: String,
        request: CreateWorktreeRequest
    ): BridgeOptionalResult<CreateWorktreeResponse> = executeOptional {
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "worktrees")
        val payload = AgyJson.encodeToString(CreateWorktreeRequest.serializer(), request)
        val body = executeJsonRequest(
            Request.Builder()
                .url(url)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .bearer(token)
                .build()
        )
        AgyJson.decodeFromString(CreateWorktreeResponse.serializer(), body)
    }

    suspend fun deleteWorktree(
        baseUrl: String,
        token: String,
        projectId: String,
        path: String,
        force: Boolean = false,
        deleteBranch: Boolean = false
    ): BridgeOptionalResult<Unit> = executeOptional {
        val cleanPath = path.trim()
        require(cleanPath.isNotEmpty()) { "worktree 路径不能为空" }
        val url = buildUrl(baseUrl, "api", "v1", "projects", projectId, "worktrees") {
            addQueryParameter("path", cleanPath)
            if (force) addQueryParameter("force", "true")
            if (deleteBranch) addQueryParameter("delete_branch", "true")
        }
        executeJsonRequest(
            Request.Builder()
                .url(url)
                .delete()
                .bearer(token)
                .build()
        )
    }

    private suspend inline fun <T> executeOptional(
        crossinline block: suspend () -> T
    ): BridgeOptionalResult<T> = try {
        BridgeOptionalResult.Success(block())
    } catch (e: BridgeApiException) {
        if (e.isUnsupportedEndpoint()) {
            BridgeOptionalResult.Unsupported(e.httpStatus)
        } else {
            throw e
        }
    }

    private suspend fun executeJsonRequest(
        request: Request,
        httpClient: OkHttpClient = client
    ): String = withContext(Dispatchers.IO) {
        val response = try {
            httpClient.newCall(request).execute()
        } catch (e: IOException) {
            throw IOException("网络连接失败：${e.message}", e)
        }
        response.use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw parseApiError(resp.code, rawBody)
            }
            rawBody
        }
    }

    private fun parseApiError(httpStatus: Int, rawBody: String): BridgeApiException {
        val parsed = runCatching {
            AgyJson.decodeFromString(ApiErrorEnvelope.serializer(), rawBody).error
        }.getOrNull()
        val flatObj = if (parsed == null) {
            runCatching { AgyJson.decodeFromString(JsonObject.serializer(), rawBody) }.getOrNull()
        } else {
            null
        }
        val flatCode = (flatObj?.get("code") as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val flatMessage = (flatObj?.get("error") as? JsonPrimitive)?.contentOrNull?.trim()
            ?: (flatObj?.get("message") as? JsonPrimitive)?.contentOrNull?.trim()

        val fallbackCode = when (httpStatus) {
            401, 403 -> ApiErrorCode.UNAUTHORIZED
            404 -> ApiErrorCode.NOT_FOUND
            409 -> ApiErrorCode.SESSION_BUSY
            else -> ApiErrorCode.INTERNAL_ERROR
        }
        val code = parsed?.code?.ifBlank { null }
            ?: flatCode.ifBlank { null }
            ?: fallbackCode
        val message = parsed?.message?.ifBlank { null }
            ?: flatMessage?.ifBlank { null }
            ?: rawBody.takeIf { it.isNotBlank() && it.length < 300 }
            ?: "HTTP $httpStatus ($code)"
        return BridgeApiException(httpStatus = httpStatus, errorCode = code, message = message)
    }

    private fun normalizeSessionProjectId(projectId: String?): String {
        val trimmed = projectId?.trim().orEmpty()
        return if (trimmed == PROJECT_FILTER_NONE) "" else trimmed
    }

    private fun buildUrl(
        baseUrl: String,
        vararg segments: String,
        queryBuilder: HttpUrl.Builder.() -> Unit = {}
    ): HttpUrl {
        val builder = baseUrl.trimEnd('/').toHttpUrl().newBuilder()
        for (segment in segments) {
            builder.addPathSegment(segment)
        }
        builder.queryBuilder()
        return builder.build()
    }

    private fun Request.Builder.bearer(token: String): Request.Builder =
        header("Authorization", "Bearer $token")
            .header("Accept", "application/json")

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_DOWNLOAD_BYTES = 25L * 1024L * 1024L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()

        internal fun parsePrewarmAvailableCommands(rawBody: String): List<SlashCommandItem> {
            val trimmed = rawBody.trim()
            if (!trimmed.startsWith("{")) return emptyList()
            return runCatching {
                AgyJson.decodeFromString(PrewarmSessionResponse.serializer(), trimmed).availableCommands
            }.getOrDefault(emptyList())
        }
    }
}

internal data class PrewarmSessionResult(
    val supported: Boolean,
    val availableCommands: List<SlashCommandItem> = emptyList()
)
