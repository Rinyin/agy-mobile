package com.agymobile

import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.remote.BridgeWebSocketClient
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.AttachmentPreviewClassifier
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.BridgeApiException
import com.agymobile.model.CreateSessionRequest
import com.agymobile.model.DiffLineType
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.PatchSessionConfigRequest
import com.agymobile.model.PromptMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class BridgeRestAndWebSocketTest {

    private lateinit var server: MockWebServer
    private lateinit var restClient: BridgeRestClient
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
        restClient = BridgeRestClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `getInfo sends Bearer header and parses server info`(): Unit = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "server_name": "ubuntu-dev-01",
                      "bridge_version": "1.0.0",
                      "agy_version": "1.5.14",
                      "auth_status": "authenticated",
                      "agy_ready": true,
                      "latest_seq": 42,
                      "active_task_count": 1,
                      "pending_permission_count": 2
                    }
                    """.trimIndent()
                )
        )

        val info = restClient.getInfo(baseUrl, "test-bearer-token")
        val recorded = server.takeRequest()

        assertEquals("GET", recorded.method)
        assertEquals("/api/v1/info", recorded.path)
        assertEquals("Bearer test-bearer-token", recorded.getHeader("Authorization"))
        assertEquals("ubuntu-dev-01", info.name)
        assertEquals("1.5.14", info.agyVersion)
        assertEquals(42L, info.latestSeq)
        assertEquals(2, info.pendingPermissionCount)
    }

    @Test
    fun `createSession parses ACP object modes and thought_level configOptions`(): Unit = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody(
                    """
                    {
                      "session_id": "sess_1",
                      "modes": {
                        "currentModeId": "plan",
                        "availableModes": [
                          {"id": "default", "name": "Default"},
                          {"id": "accept-edits", "name": "Accept edits"},
                          {"id": "auto", "name": "Auto"},
                          {"id": "plan", "name": "Plan"}
                        ]
                      },
                      "configOptions": [
                        {
                          "id": "model",
                          "name": "Model",
                          "category": "model",
                          "currentValue": "gemini-4-neon",
                          "options": [{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}]
                        },
                        {
                          "id": "thought_level",
                          "name": "Thinking Level",
                          "category": "thought_level",
                          "currentValue": "high",
                          "options": [
                            {"value": "low", "name": "Low"},
                            {"value": "high", "name": "High"},
                            {"value": "xhigh", "name": "Extra"}
                          ]
                        }
                      ]
                    }
                    """.trimIndent()
                )
        )

        val resp = restClient.createSession(
            baseUrl = baseUrl,
            token = "tok",
            request = CreateSessionRequest(projectId = "backend", sandbox = true, title = "Fix bug")
        )
        val cfg = resp.toSessionConfigOptions()

        assertEquals("sess_1", resp.resolvedSessionId())
        assertEquals("plan", cfg.resolvedCurrentModeId)
        assertEquals(4, cfg.resolvedModes.size)
        assertEquals("gemini-4-neon", cfg.modelOption?.currentValue)
        assertEquals("high", cfg.thinkingOption?.currentValue)
        assertEquals(3, cfg.thinkingOption?.options?.size)
    }

    @Test
    fun `patchSessionConfig sends thinking_level and parses refreshed options`(): Unit = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"session_id":"sess_1","config_options":[]}""")
        )

        restClient.patchSessionConfig(
            baseUrl = baseUrl,
            token = "tok",
            sessionId = "sess_1",
            request = PatchSessionConfigRequest(model = "gemini-4-neon", thinkingLevel = "xhigh", mode = "auto")
        )
        val recorded = server.takeRequest()
        assertEquals("PATCH", recorded.method)
        assertEquals("/api/v1/sessions/sess_1/config", recorded.path)
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"thinking_level\":\"xhigh\""))
        assertTrue(body.contains("\"mode\":\"auto\""))
    }

    @Test
    fun `parses unified API errors such as PATH_OUT_OF_BOUNDS and AGY_AUTH_REQUIRED`(): Unit = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":{"code":"PATH_OUT_OF_BOUNDS","message":"symlink escapes project root"}}""")
        )
        try {
            restClient.getProjectFile(baseUrl, "tok", "backend", "../../etc/passwd")
            fail("Expected BridgeApiException")
        } catch (e: BridgeApiException) {
            assertEquals(403, e.httpStatus)
            assertEquals(ApiErrorCode.PATH_OUT_OF_BOUNDS, e.errorCode)
            assertTrue(e.message.contains("symlink"))
        }

        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"code":"AGY_AUTH_REQUIRED","message":"run agy acp --login"}}""")
        )
        try {
            restClient.listSessions(baseUrl, "tok")
            fail("Expected BridgeApiException")
        } catch (e: BridgeApiException) {
            assertEquals(401, e.httpStatus)
            assertEquals(ApiErrorCode.AGY_AUTH_REQUIRED, e.errorCode)
        }
    }

    @Test
    fun `parses bridge-sec GitStatus, GitDiff, and GitLog payloads`(): Unit = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "branch": "main",
                  "ahead": 1,
                  "behind": 0,
                  "staged": [{"path": "cmd/main.go", "status": "M", "staged": true, "added": 12, "deleted": 3}],
                  "unstaged": [],
                  "untracked": [{"path": "notes.txt", "status": "?", "staged": false, "added": 0, "deleted": 0}]
                }
                """.trimIndent()
            )
        )
        val status = restClient.getGitStatus(baseUrl, "tok", "backend")
        assertEquals("main", status.branch)
        assertEquals(12, status.staged.first().additions)
        assertEquals(3, status.staged.first().deletions)
        assertEquals(2, status.dirtyCount)

        val diffText = """
            diff --git a/app.go b/app.go
            --- a/app.go
            +++ b/app.go
            @@ -10,3 +10,4 @@ func main() {
             fmt.Println("hi")
            -oldLine()
            +newLine()
            +extraLine()
        """.trimIndent()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"path":"app.go","staged":false,"diff":${kotlinx.serialization.json.JsonPrimitive(diffText)}}"""
            )
        )
        val diffResp = restClient.getGitDiff(baseUrl, "tok", "backend", "app.go", staged = false)
        val files = diffResp.parsedFiles()
        assertEquals(1, files.size)
        assertEquals("app.go", files[0].path)
        assertEquals(2, files[0].additions)
        assertEquals(1, files[0].deletions)
        val hunkLines = files[0].hunks.first().lines
        assertTrue(hunkLines.any { it.type == DiffLineType.DELETE && it.oldLineNumber == 11 })
        assertTrue(hunkLines.any { it.type == DiffLineType.ADD && it.newLineNumber == 11 })
    }

    @Test
    fun `uploadAttachment posts multipart file part with Bearer header`(): Unit = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"attachment_id":"att_1","kind":"image","filename":"shot.png","mime_type":"image/png","size":4}"""
            )
        )
        val uploaded = restClient.uploadAttachment(
            baseUrl = baseUrl,
            token = "tok",
            sessionId = "sess_1",
            filename = "shot.png",
            mimeType = "image/png",
            bytes = byteArrayOf(1, 2, 3, 4)
        )
        val recorded = server.takeRequest()
        assertEquals("/api/v1/sessions/sess_1/attachments", recorded.path)
        assertTrue(recorded.getHeader("Content-Type").orEmpty().startsWith("multipart/form-data"))
        assertEquals("att_1", uploaded.attachmentId)
        assertEquals("image", uploaded.kind)
    }

    @Test
    fun `WebSocket connects with after_seq and replays on reconnectNow`(): Unit = runBlocking {
        val lastSeq = AtomicLong(15L)
        val serverSockets = CopyOnWriteArrayList<WebSocket>()

        // First WS connection: sends seq=16
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets.add(webSocket)
                    webSocket.send(
                        """{"seq":16,"ts":"2026-12-01T15:30:00Z","session_id":"s1","type":"session.update","payload":{"kind":"message_chunk","text":"hello"}}"""
                    )
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            })
        )
        // Second WS connection after reconnectNow(): sends seq=17
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverSockets.add(webSocket)
                    webSocket.send(
                        """{"seq":17,"ts":"2026-12-01T15:30:01Z","session_id":"s1","type":"session.update","payload":{"kind":"message_chunk","text":" world"}}"""
                    )
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }
            })
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val testHttpClient = OkHttpClient.Builder().build()
        val wsClient = BridgeWebSocketClient(
            serverId = "srv1",
            baseUrl = baseUrl,
            tokenProvider = { "ws-token" },
            lastAckedSeqProvider = { lastSeq.get() },
            scope = scope,
            baseHttpClient = testHttpClient
        )
        val firstEvent = CompletableDeferred<Long>()
        val secondEvent = CompletableDeferred<Long>()
        val collectJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            wsClient.events.collect { env ->
                lastSeq.set(env.seq)
                if (env.seq == 16L) firstEvent.complete(env.seq)
                if (env.seq == 17L) secondEvent.complete(env.seq)
            }
        }
        try {
            wsClient.start()
            assertEquals(16L, withTimeout(5_000L) { firstEvent.await() })
            val firstReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/api/v1/ws?after_seq=15", firstReq.path)
            assertEquals("Bearer ws-token", firstReq.getHeader("Authorization"))

            wsClient.reconnectNow()
            assertEquals(17L, withTimeout(5_000L) { secondEvent.await() })
            val secondReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("/api/v1/ws?after_seq=16", secondReq.path)
        } finally {
            wsClient.stop()
            collectJob.cancel()
            serverSockets.forEach { ws ->
                runCatching { ws.close(1000, "test_done") }
                runCatching { ws.cancel() }
            }
            testHttpClient.connectionPool.evictAll()
            testHttpClient.dispatcher.executorService.shutdown()
            scope.cancel()
        }
    }

    @Test
    fun `WebSocket replays a full burst after the consumer stalls`(): Unit = runBlocking {
        val sockets = CopyOnWriteArrayList<WebSocket>()
        fun burst(fromSeq: Long) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets.add(webSocket)
                for (seq in fromSeq..300L) {
                    webSocket.send("""{"seq":$seq,"session_id":"s1","type":"session.update","payload":{}}""")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        })

        server.enqueue(burst(1))
        server.enqueue(burst(2))
        val lastSeq = AtomicLong(0L)
        val releaseConsumer = CompletableDeferred<Unit>()
        val firstApplied = CompletableDeferred<Unit>()
        val replayApplied = CompletableDeferred<List<Long>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val httpClient = OkHttpClient.Builder().build()
        val client = BridgeWebSocketClient(
            serverId = "srv1",
            baseUrl = baseUrl,
            tokenProvider = { "ws-token" },
            lastAckedSeqProvider = { lastSeq.get() },
            scope = scope,
            baseHttpClient = httpClient
        )
        val collector = scope.launch {
            val received = mutableListOf<Long>()
            client.events.collect { event ->
                received.add(event.seq)
                lastSeq.set(event.seq)
                if (event.seq == 1L) {
                    firstApplied.complete(Unit)
                    releaseConsumer.await()
                }
                if (event.seq == 300L) replayApplied.complete(received.toList())
            }
        }

        try {
            client.start()
            withTimeout(5_000L) { firstApplied.await() }
            assertEquals("/api/v1/ws?after_seq=0", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertEquals("/api/v1/ws?after_seq=1", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            releaseConsumer.complete(Unit)
            assertEquals((1L..300L).toList(), withTimeout(5_000L) { replayApplied.await() })
        } finally {
            client.stop()
            collector.cancel()
            sockets.forEach { it.close(1000, "test_done") }
            httpClient.connectionPool.evictAll()
            httpClient.dispatcher.executorService.shutdown()
            scope.cancel()
        }
    }

    @Test
    fun `sync snapshot never advances durable last_acked_seq watermark even if seq is non-zero`() {
        val snapshotWithSeq = EventEnvelope(seq = 120L, type = EventType.SYNC_SNAPSHOT)
        val snapshotZeroSeq = EventEnvelope(seq = 0L, type = EventType.SYNC_SNAPSHOT)
        val realEvent = EventEnvelope(seq = 116L, type = EventType.PERMISSION_REQUESTED)
        val zeroSeqEvent = EventEnvelope(seq = 0L, type = EventType.SERVER_STATUS)

        assertFalse(AgyRepository.shouldAdvanceAckedSeq(snapshotWithSeq))
        assertFalse(AgyRepository.shouldAdvanceAckedSeq(snapshotZeroSeq))
        assertFalse(AgyRepository.shouldAdvanceAckedSeq(zeroSeqEvent))
        assertTrue(AgyRepository.shouldAdvanceAckedSeq(realEvent))
    }

    @Test
    fun `supports projectless createSession, mid-run interjection queue and cancel, and session activity endpoint`(): Unit = runBlocking {
        // 1. Projectless CLI session creation sends empty project_id
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"session":{"session_id":"sess_cli","project_id":"","cwd":"/home/u/.local/share/agy-bridge/workspace","status":"idle"}}"""
            )
        )
        val created = restClient.createSession(baseUrl, "tok", CreateSessionRequest(projectId = "", sandbox = false))
        val createReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/v1/sessions", createReq.path)
        assertTrue(createReq.body.readUtf8().contains("\"project_id\":\"\""))
        assertEquals("sess_cli", created.resolvedSessionId())
        assertTrue(created.session!!.isProjectless)

        // 2. Mid-run interjection queued response
        server.enqueue(
            MockResponse().setResponseCode(202).setBody(
                """{"turn_id":"","queue_id":"q_77","accepted":true,"queued":true,"position":1}"""
            )
        )
        val queuedResp = restClient.sendPrompt(
            baseUrl = baseUrl,
            token = "tok",
            sessionId = "sess_cli",
            text = "先别改这个文件",
            mode = PromptMode.QUEUE
        )
        val promptReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertTrue(promptReq.body.readUtf8().contains("\"mode\":\"queue\""))
        assertTrue(queuedResp.queued)
        assertEquals("q_77", queuedResp.queueId)
        assertEquals(1, queuedResp.position)

        // 3. Cancel queued prompt
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"cancelled":true}"""))
        restClient.cancelQueuedPrompt(baseUrl, "tok", "sess_cli", "q_77")
        val cancelReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("DELETE", cancelReq.method)
        assertEquals("/api/v1/sessions/sess_cli/queue/q_77", cancelReq.path)

        // 4. Fetch session activity (subagents + swarm + queued_prompts)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "activity": {
                    "subagents": [
                      {
                        "id": "conv_1",
                        "tool_call_id": "tc_sub_1",
                        "role": "debugger",
                        "type_name": "code-investigator",
                        "model": "gemini-4-neon",
                        "status": "running",
                        "prompt": "Trace crash",
                        "last_update": "Inspecting stack"
                      }
                    ],
                    "swarm": {
                      "active": true,
                      "title": "AgyMobile Swarm",
                      "goal_title": "Ship v0.3",
                      "goal_line": "60fps + Swarm panel",
                      "members": [
                        {"name": "android-core", "role": "worker", "model": "Gemini", "state": "working", "task": "Data layer", "last_post_seq": 100}
                      ],
                      "threads": [
                        {"id": "t1", "title": "Android", "goal": "Smooth UI", "tasks": ["T1"]}
                      ],
                      "messages": [
                        {"seq": 100, "agent": "android-core", "text": "@android-ui ready", "time": "2026-12-02 02:59:21", "kind": "post"}
                      ],
                      "board_head": 100
                    }
                  },
                  "queued_prompts": [
                    {"queue_id": "q_88", "text": "追加一个单测", "position": 1}
                  ]
                }
                """.trimIndent()
            )
        )
        val actResp = restClient.getSessionActivity(baseUrl, "tok", "sess_cli")
        val actReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", actReq.method)
        assertEquals("/api/v1/sessions/sess_cli/activity", actReq.path)
        assertNotNull(actResp.activity)
        assertEquals(1, actResp.activity!!.subagents.size)
        assertEquals("debugger", actResp.activity!!.subagents[0].role)
        assertTrue(actResp.activity!!.hasSwarm)
        assertEquals(1, actResp.activity!!.swarm!!.workingCount)
        assertEquals(100, actResp.activity!!.swarm!!.boardHead)
        assertEquals(1, actResp.queuedPrompts.size)
        assertEquals("q_88", actResp.queuedPrompts[0].queueId)
    }

    @Test
    fun `downloads authenticated attachments and classifies image, text, truncated UTF-8, binary, and 404`(): Unit = runBlocking {
        val tempDir = Files.createTempDirectory("agy-att-test").toFile()
        try {
            assertEquals(
                "$baseUrl/api/v1/sessions/sess_1/attachments/att_img",
                restClient.buildAttachmentUrl(baseUrl, "sess_1", "att_img")
            )

            // 1. Image download
            val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "image/png")
                    .setHeader("X-Content-Type-Options", "nosniff")
                    .setBody(Buffer().write(pngBytes))
            )
            val imgDest = File(tempDir, "shot.png")
            val imgDownloaded = restClient.downloadAttachment(baseUrl, "secret-tok", "sess_1", "att_img", imgDest)
            val imgReq = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("GET", imgReq.method)
            assertEquals("/api/v1/sessions/sess_1/attachments/att_img", imgReq.path)
            assertEquals("Bearer secret-tok", imgReq.getHeader("Authorization"))
            assertEquals("image/png", imgDownloaded.mimeType)
            assertEquals(pngBytes.size.toLong(), imgDownloaded.sizeBytes)
            assertArrayEquals(pngBytes, imgDest.readBytes())

            val imgState = AttachmentPreviewClassifier.classifyFileForPreview(
                file = imgDest,
                filename = "shot.png",
                kind = "image",
                mimeType = imgDownloaded.mimeType
            )
            assertTrue(imgState is AttachmentPreviewState.ImageReady)
            assertEquals(imgDest.absolutePath, (imgState as AttachmentPreviewState.ImageReady).filePath)

            // 2. Text download + UTF-8 truncation boundary safety
            val textBody = "你好世界\nline2=ok\n"
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain; charset=utf-8")
                    .setBody(textBody)
            )
            val txtDest = File(tempDir, "notes.log")
            val txtDownloaded = restClient.downloadAttachment(baseUrl, "secret-tok", "sess_1", "att_txt", txtDest)
            assertEquals("text/plain", txtDownloaded.mimeType)

            val fullText = AttachmentPreviewClassifier.classifyFileForPreview(
                file = txtDest,
                filename = "notes.log",
                kind = "file",
                mimeType = txtDownloaded.mimeType
            ) as AttachmentPreviewState.TextReady
            assertEquals(textBody, fullText.content)
            assertFalse(fullText.truncated)

            // Truncate right in the middle of a 3-byte UTF-8 CJK rune (5 bytes splits '好' at bytes 3..5)
            val truncatedText = AttachmentPreviewClassifier.classifyFileForPreview(
                file = txtDest,
                filename = "notes.log",
                kind = "file",
                mimeType = "text/plain",
                maxTextBytes = 5
            ) as AttachmentPreviewState.TextReady
            assertTrue(truncatedText.truncated)
            assertEquals("你", truncatedText.content)

            // 3. Explicit PDF & binary NUL bytes -> BinaryReady (never garbled text)
            val pdfFile = File(tempDir, "report.pdf").apply { writeText("%PDF-1.7\n1 0 obj\n") }
            val pdfState = AttachmentPreviewClassifier.classifyFileForPreview(
                file = pdfFile,
                filename = "report.pdf",
                kind = "file",
                mimeType = "application/pdf"
            )
            assertTrue(pdfState is AttachmentPreviewState.BinaryReady)

            val binFile = File(tempDir, "blob.dat").apply { writeBytes(byteArrayOf(0x41, 0x00, 0x42, 0xFF.toByte())) }
            val binState = AttachmentPreviewClassifier.classifyFileForPreview(
                file = binFile,
                filename = "blob.dat",
                kind = "file",
                mimeType = "application/octet-stream"
            )
            assertTrue(binState is AttachmentPreviewState.BinaryReady)

            // 4. 404 expired attachment throws BridgeApiException and leaves no stray temp files
            server.enqueue(
                MockResponse()
                    .setResponseCode(404)
                    .setBody("""{"error":{"code":"NOT_FOUND","message":"attachment expired"}}""")
            )
            val missingDest = File(tempDir, "missing.png")
            try {
                restClient.downloadAttachment(baseUrl, "secret-tok", "sess_1", "att_gone", missingDest)
                fail("Expected 404 BridgeApiException")
            } catch (e: BridgeApiException) {
                assertEquals(404, e.httpStatus)
                assertEquals(ApiErrorCode.NOT_FOUND, e.errorCode)
            }
            assertFalse(missingDest.exists())
            assertTrue(tempDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `activateSession sends parent_session_id, title, and role for child subagent sessions`(): Unit = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "session": {
                    "session_id": "child_uuid_1",
                    "project_id": "agy-mobile",
                    "cwd": "/www/rinyi/agy-mobile",
                    "title": "verifier",
                    "status": "idle"
                  },
                  "config_options": [
                    {
                      "id": "model",
                      "name": "Model",
                      "category": "model",
                      "currentValue": "gemini-4-neon",
                      "options": [{"value": "gemini-4-neon", "name": "Gemini 4 Neon"}]
                    }
                  ]
                }
                """.trimIndent()
            )
        )

        val resp = restClient.activateSession(
            baseUrl = baseUrl,
            token = "tok",
            sessionId = "child_uuid_1",
            parentSessionId = "parent_uuid_0",
            title = "verifier",
            role = "worker"
        )
        val req = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("POST", req.method)
        assertEquals("/api/v1/sessions/child_uuid_1/activate", req.path)
        val reqBody = req.body.readUtf8()
        assertTrue(reqBody.contains("\"parent_session_id\":\"parent_uuid_0\""))
        assertTrue(reqBody.contains("\"title\":\"verifier\""))
        assertTrue(reqBody.contains("\"role\":\"worker\""))
        assertNotNull(resp.session)
        assertEquals("child_uuid_1", resp.session!!.sessionId)
        assertEquals("verifier", resp.session!!.title)
        assertEquals("gemini-4-neon", resp.toSessionConfigOptions().modelOption?.currentValue)
    }

    @Test
    fun `getQuota decodes model groups, buckets, credits, tier, refresh query, and unavailable mode`(): Unit = runBlocking {
        // 1. Default cached fetch (no refresh param)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "available": true,
                  "unavailable_reason": "",
                  "tier": {
                    "name": "Google AI Ultra",
                    "id": "g1-ultra-tier",
                    "upgrade_uri": ""
                  },
                  "description": "Within each group, models share a weekly limit and a 5-hour limit.",
                  "groups": [
                    {
                      "name": "Gemini Models",
                      "description": "Models within this group: Gemini 4 Neon, Gemini 4 Carbon",
                      "buckets": [
                        {
                          "id": "gemini-weekly",
                          "name": "Weekly Limit Remaining",
                          "description": "You have used some of your weekly limit.",
                          "window": "weekly",
                          "remaining_fraction": 0.9186,
                          "remaining_percent": 91.9,
                          "reset_time": "2026-12-08T08:01:17Z"
                        },
                        {
                          "id": "gemini-5h",
                          "name": "Five Hour Limit Remaining",
                          "window": "5h",
                          "remaining_fraction": 0.9115,
                          "remaining_percent": 0.0,
                          "reset_time": "2026-12-01T23:01:17Z"
                        }
                      ]
                    },
                    {
                      "name": "Claude and GPT models",
                      "description": "Models within this group: Claude Opus 5.5, Claude Sonnet 5.5",
                      "buckets": [
                        {
                          "id": "3p-5h",
                          "name": "Five Hour Limit Remaining",
                          "window": "5h",
                          "remaining_fraction": 1.0,
                          "remaining_percent": 100.0,
                          "reset_time": ""
                        }
                      ]
                    }
                  ],
                  "credits": {
                    "available": true,
                    "remaining_credits": 250.5
                  },
                  "fetched_at": "2026-12-02T04:05:00Z"
                }
                """.trimIndent()
            )
        )

        val snap = restClient.getQuota(baseUrl = baseUrl, token = "quota-tok", refresh = false)
        val req1 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", req1.method)
        assertEquals("/api/v1/quota", req1.path)
        assertEquals("Bearer quota-tok", req1.getHeader("Authorization"))
        assertTrue(snap.available)
        assertEquals("Google AI Ultra", snap.tier?.name)
        assertEquals("g1-ultra-tier", snap.tier?.id)
        assertEquals(2, snap.groups.size)
        assertEquals("Gemini Models", snap.groups[0].name)
        assertEquals(2, snap.groups[0].buckets.size)
        assertEquals(91.9, snap.groups[0].buckets[0].effectivePercent, 0.001)
        assertEquals(0.9186f, snap.groups[0].buckets[0].fraction, 0.0005f)
        // Fallback computation from remainingFraction when remainingPercent is 0
        assertEquals(91.2, snap.groups[0].buckets[1].effectivePercent, 0.001)
        // Unused 5h bucket with normalized blank reset_time
        assertEquals("", snap.groups[1].buckets[0].resetTime)
        assertEquals(100.0, snap.groups[1].buckets[0].effectivePercent, 0.001)
        assertEquals(1.0f, snap.groups[1].buckets[0].fraction, 0.0005f)
        assertTrue(snap.credits.available)
        assertEquals(250.5, snap.credits.remainingCredits, 0.001)
        assertEquals("2026-12-02T04:05:00Z", snap.fetchedAt)

        // 2. Force refresh + unavailable (e.g. GEMINI_API_KEY mode)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "available": false,
                  "unavailable_reason": "Usage limits are not available when using GEMINI_API_KEY.",
                  "tier": null,
                  "description": "",
                  "groups": [],
                  "credits": {
                    "available": false,
                    "remaining_credits": 0
                  },
                  "fetched_at": "2026-12-02T04:06:00Z"
                }
                """.trimIndent()
            )
        )

        val unavail = restClient.getQuota(baseUrl = baseUrl, token = "quota-tok", refresh = true)
        val req2 = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("GET", req2.method)
        assertEquals("/api/v1/quota?refresh=true", req2.path)
        assertFalse(unavail.available)
        assertTrue(unavail.unavailableReason.contains("GEMINI_API_KEY"))
        assertNull(unavail.tier)
        assertTrue(unavail.groups.isEmpty())
        assertFalse(unavail.credits.available)
    }
}
