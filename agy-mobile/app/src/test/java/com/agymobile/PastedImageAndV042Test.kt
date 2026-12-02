package com.agymobile

import android.net.Uri
import com.agymobile.data.local.AgyDatabase
import com.agymobile.data.local.SessionEntity
import com.agymobile.data.remote.BridgeRestClient
import com.agymobile.data.repository.AgyRepositoryContract
import com.agymobile.data.repository.ChatEventAccumulator
import com.agymobile.data.repository.ClipboardInspectionHint
import com.agymobile.data.repository.IncrementalChatAccumulator
import com.agymobile.data.repository.PastedImageHelper
import com.agymobile.model.AddMcpServerRequest
import com.agymobile.model.AgentActivity
import com.agymobile.model.AgentListResponse
import com.agymobile.model.AgyJson
import com.agymobile.model.ApiErrorCode
import com.agymobile.model.AttachmentPreviewState
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.AttachmentUploadResult
import com.agymobile.model.BridgeApiException
import com.agymobile.model.BtwResponse
import com.agymobile.model.CancelSessionRequest
import com.agymobile.model.CancelSessionResponse
import com.agymobile.model.ChatItem
import com.agymobile.model.ConnectionState
import com.agymobile.model.ContextUsage
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.FileContentResponse
import com.agymobile.model.FileTreeResponse
import com.agymobile.model.ForkSessionRequest
import com.agymobile.model.ForkSessionResponse
import com.agymobile.model.GitDiffResponse
import com.agymobile.model.GitLogResponse
import com.agymobile.model.GitStatusResponse
import com.agymobile.model.McpListResponse
import com.agymobile.model.PatchSessionConfigRequest
import com.agymobile.model.PendingAttachment
import com.agymobile.model.PendingPermission
import com.agymobile.model.PermissionOption
import com.agymobile.model.PluginListResponse
import com.agymobile.model.ProjectSummary
import com.agymobile.model.PromptMode
import com.agymobile.model.PromptResponse
import com.agymobile.model.ProxyStatus
import com.agymobile.model.QueuedPromptItem
import com.agymobile.model.QuotaSnapshot
import com.agymobile.model.RecentSessionConfig
import com.agymobile.model.RespondPermissionResponse
import com.agymobile.model.RewindSessionRequest
import com.agymobile.model.RewindSessionResponse
import com.agymobile.model.RiskLevel
import com.agymobile.model.ServerProfile
import com.agymobile.model.SessionActivityResponse
import com.agymobile.model.SessionBranchesResponse
import com.agymobile.model.SessionConfigOptions
import com.agymobile.model.SessionMetrics
import com.agymobile.model.SessionSummary
import com.agymobile.model.SlashCommandItem
import com.agymobile.model.SlashCommandMatcher
import com.agymobile.model.SwarmMember
import com.agymobile.model.SystemPermissionsStatus
import com.agymobile.model.ToolCallStatus
import com.agymobile.model.TurnMetrics
import com.agymobile.model.UpdateProxyRequest
import com.agymobile.state.AgyMainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class PastedImageAndV042Test {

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

    private fun jsonObj(raw: String): JsonObject =
        AgyJson.decodeFromString(JsonObject.serializer(), raw)

    private fun fakePngBytes(payloadSize: Int = 64): ByteArray {
        val header = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        return header + ByteArray(payloadSize) { (it % 251).toByte() }
    }

    private fun fakeJpegBytes(): ByteArray =
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)

    private fun fakeWebpBytes(): ByteArray =
        "RIFF\u0024\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)

    private fun fakeGifBytes(): ByteArray =
        "GIF89a\u0001\u0000\u0001\u0000".toByteArray(Charsets.ISO_8859_1)

    private fun fakeBmpBytes(): ByteArray =
        "BM\u0036\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)

    private fun fakeHeicBytes(): ByteArray =
        byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray(Charsets.US_ASCII)

    private fun fakeAvifBytes(): ByteArray =
        byteArrayOf(0, 0, 0, 24) + "ftypavif".toByteArray(Charsets.US_ASCII)

    // -------------------------------------------------------------------------
    // 1. PastedImageHelper: MIME Sniffing, Normalization, Filtering & Caching
    // -------------------------------------------------------------------------

    @Test
    fun `sniffImageMimeFromHeader detects PNG, JPEG, GIF, WebP, BMP, HEIC, AVIF and rejects non-images`() {
        assertEquals("image/png", PastedImageHelper.sniffImageMimeFromHeader(fakePngBytes()))
        assertEquals("image/jpeg", PastedImageHelper.sniffImageMimeFromHeader(fakeJpegBytes()))
        assertEquals("image/gif", PastedImageHelper.sniffImageMimeFromHeader(fakeGifBytes()))
        assertEquals("image/webp", PastedImageHelper.sniffImageMimeFromHeader(fakeWebpBytes()))
        assertEquals("image/bmp", PastedImageHelper.sniffImageMimeFromHeader(fakeBmpBytes()))
        assertEquals("image/heic", PastedImageHelper.sniffImageMimeFromHeader(fakeHeicBytes()))
        assertEquals("image/avif", PastedImageHelper.sniffImageMimeFromHeader(fakeAvifBytes()))

        assertNull(PastedImageHelper.sniffImageMimeFromHeader("%PDF-1.7\n".toByteArray()))
        assertNull(PastedImageHelper.sniffImageMimeFromHeader("plain text clipboard".toByteArray()))
        assertNull(PastedImageHelper.sniffImageMimeFromHeader(ByteArray(0)))
    }

    @Test
    fun `normalizeImageMimeType and extensionForImageMime canonicalize aliases and reject SVG`() {
        // Magic bytes win over misleading declared MIME
        assertEquals(
            "image/webp",
            PastedImageHelper.normalizeImageMimeType(
                rawMime = "application/octet-stream",
                filename = "blob.bin",
                headerBytes = fakeWebpBytes()
            )
        )
        assertEquals("image/jpeg", PastedImageHelper.normalizeImageMimeType("image/jpg"))
        assertEquals("image/png", PastedImageHelper.normalizeImageMimeType("image/x-png; charset=binary"))
        assertEquals("image/bmp", PastedImageHelper.normalizeImageMimeType("image/x-ms-bmp"))
        assertEquals("image/png", PastedImageHelper.normalizeImageMimeType("image/*"))
        assertEquals("image/jpeg", PastedImageHelper.normalizeImageMimeType(null, filename = "photo.JPEG"))
        assertNull(PastedImageHelper.normalizeImageMimeType("image/svg+xml"))
        assertNull(PastedImageHelper.normalizeImageMimeType("application/pdf", filename = "spec.pdf"))

        assertEquals("jpg", PastedImageHelper.extensionForImageMime("image/jpeg"))
        assertEquals("jpg", PastedImageHelper.extensionForImageMime("image/jpg"))
        assertEquals("png", PastedImageHelper.extensionForImageMime("image/png"))
        assertEquals("webp", PastedImageHelper.extensionForImageMime("image/webp"))
        assertEquals("gif", PastedImageHelper.extensionForImageMime("image/gif"))
        assertEquals("bmp", PastedImageHelper.extensionForImageMime("image/bmp"))
        assertEquals("heic", PastedImageHelper.extensionForImageMime("image/heic"))
        assertEquals("png", PastedImageHelper.extensionForImageMime("application/octet-stream"))
    }

    @Test
    fun `shouldInspectClipboardForImage and isImageClipCandidate filter image vs text clips cleanly`() {
        // Plain text NEVER triggers primaryClip inspection (avoids Android 12+ clipboard toast spam)
        assertEquals(
            ClipboardInspectionHint.NOT_IMAGE,
            PastedImageHelper.shouldInspectClipboardForImage(listOf("text/plain"))
        )
        assertEquals(
            ClipboardInspectionHint.NOT_IMAGE,
            PastedImageHelper.shouldInspectClipboardForImage(listOf("text/plain", "text/html"))
        )
        assertEquals(
            ClipboardInspectionHint.NOT_IMAGE,
            PastedImageHelper.shouldInspectClipboardForImage(listOf("text/plain", "text/uri-list"))
        )
        assertEquals(
            ClipboardInspectionHint.DEFINITE_IMAGE,
            PastedImageHelper.shouldInspectClipboardForImage(listOf("image/png"))
        )
        assertEquals(
            ClipboardInspectionHint.DEFINITE_IMAGE,
            PastedImageHelper.shouldInspectClipboardForImage(listOf("text/plain", "image/jpeg"))
        )
        assertEquals(
            ClipboardInspectionHint.MAYBE_IMAGE_URI,
            PastedImageHelper.shouldInspectClipboardForImage(listOf("text/uri-list"))
        )

        // Per-item URI filtering
        assertTrue(PastedImageHelper.isImageClipCandidate(listOf("image/png"), "image/png", "shot.png"))
        assertTrue(PastedImageHelper.isImageClipCandidate(listOf("text/uri-list"), "application/octet-stream", "clip.webp"))
        assertTrue(PastedImageHelper.isImageClipCandidate(listOf("image/*"), null, null))
        assertFalse(PastedImageHelper.isImageClipCandidate(listOf("image/*"), "application/pdf", "doc.pdf"))
        assertFalse(PastedImageHelper.isImageClipCandidate(listOf("text/uri-list"), "text/plain", "notes.txt"))
        assertFalse(PastedImageHelper.isImageClipCandidate(listOf("text/uri-list"), "image/svg+xml", "icon.svg"))
    }

    @Test
    fun `buildClipboardSignature and buildPastedImageFilename produce stable dedupe keys and clean names`() {
        val sigA = PastedImageHelper.buildClipboardSignature(1700000000L, "Screenshot", listOf("image/png", "text/uri-list"))
        val sigB = PastedImageHelper.buildClipboardSignature(1700000000L, "Screenshot", listOf("text/uri-list", "image/png"))
        val sigC = PastedImageHelper.buildClipboardSignature(1700000005L, "Screenshot", listOf("image/png", "text/uri-list"))
        assertEquals(sigA, sigB)
        assertNotEquals(sigA, sigC)

        val fixedEpoch = Instant.parse("2026-12-01T14:25:36Z").toEpochMilli()
        val genericName = PastedImageHelper.buildPastedImageFilename(
            displayName = "image",
            resolvedMime = "image/png",
            nowEpochMs = fixedEpoch,
            uniqueSuffix = "ab12cd",
            zoneId = ZoneOffset.UTC
        )
        assertEquals("pasted-image-20261201-142536-ab12cd.png", genericName)

        val numericName = PastedImageHelper.buildPastedImageFilename(
            displayName = "1000048291.jpeg",
            resolvedMime = "image/jpeg",
            nowEpochMs = fixedEpoch,
            uniqueSuffix = "ef3456",
            zoneId = ZoneOffset.UTC
        )
        assertEquals("pasted-image-20261201-142536-ef3456.jpg", numericName)

        val meaningfulName = PastedImageHelper.buildPastedImageFilename(
            displayName = "crash_dialog.bmp",
            resolvedMime = "image/png",
            nowEpochMs = fixedEpoch,
            uniqueSuffix = "99aabb",
            zoneId = ZoneOffset.UTC
        )
        assertEquals("crash_dialog_99aabb.png", meaningfulName)
    }

    @Test
    fun `copyStreamToPastedCache writes durable file, enforces size limit, rejects empty or non-image, and prunes`() {
        val tmpCache = Files.createTempDirectory("agy-pasted-test").toFile()
        try {
            val fixedEpoch = Instant.parse("2026-12-01T10:00:00Z").toEpochMilli()
            val pngBytes = fakePngBytes(128)

            // Valid PNG stream with generic octet-stream hint -> sniffed as image/png
            val cached = PastedImageHelper.copyStreamToPastedCache(
                input = ByteArrayInputStream(pngBytes),
                cacheDir = tmpCache,
                hintedMime = "application/octet-stream",
                hintedDisplayName = "clipboard",
                nowEpochMs = fixedEpoch,
                uniqueSuffix = "112233",
                zoneId = ZoneOffset.UTC
            )
            assertTrue(cached.file.exists())
            assertEquals("pasted-image-20261201-100000-112233.png", cached.filename)
            assertEquals("image/png", cached.mimeType)
            assertEquals(pngBytes.size.toLong(), cached.sizeBytes)
            assertEquals(PastedImageHelper.PASTED_ATTACHMENTS_DIR, cached.file.parentFile?.name)
            // Zero leftover .tmp files
            assertTrue(cached.file.parentFile?.listFiles()?.none { it.name.endsWith(".tmp") } == true)

            // Oversized stream rejected cleanly & temp file removed
            try {
                PastedImageHelper.copyStreamToPastedCache(
                    input = ByteArrayInputStream(fakePngBytes(512)),
                    cacheDir = tmpCache,
                    hintedMime = "image/png",
                    hintedDisplayName = "huge.png",
                    maxBytes = 100L,
                    nowEpochMs = fixedEpoch
                )
                fail("Expected IllegalArgumentException for oversized pasted image")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("20 MB"))
            }
            assertTrue(File(tmpCache, PastedImageHelper.PASTED_ATTACHMENTS_DIR).listFiles()?.none { it.name.endsWith(".tmp") } == true)

            // Empty 0-byte stream rejected cleanly
            try {
                PastedImageHelper.copyStreamToPastedCache(
                    input = ByteArrayInputStream(ByteArray(0)),
                    cacheDir = tmpCache,
                    hintedMime = "image/png",
                    hintedDisplayName = "empty.png",
                    nowEpochMs = fixedEpoch
                )
                fail("Expected IllegalArgumentException for empty stream")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("为空"))
            }

            // Non-image stream without image MIME rejected cleanly
            try {
                PastedImageHelper.copyStreamToPastedCache(
                    input = ByteArrayInputStream("not an image".toByteArray()),
                    cacheDir = tmpCache,
                    hintedMime = "text/plain",
                    hintedDisplayName = "readme.txt",
                    nowEpochMs = fixedEpoch
                )
                fail("Expected IllegalArgumentException for non-image stream")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("不支持") || expected.message.orEmpty().contains("不是受支持"))
            }

            // Pruning cleans stale .tmp, expired files, and excess count
            val dir = File(tmpCache, PastedImageHelper.PASTED_ATTACHMENTS_DIR)
            cached.file.setLastModified(fixedEpoch - 5_000L)
            val staleTmp = File(dir, "leftover.tmp").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val expiredFile = File(dir, "old.png").apply {
                writeBytes(pngBytes)
                setLastModified(fixedEpoch - PastedImageHelper.PASTED_FILE_TTL_MS - 10_000L)
            }
            val recentA = File(dir, "recentA.png").apply {
                writeBytes(pngBytes)
                setLastModified(fixedEpoch - 3_000L)
            }
            val recentB = File(dir, "recentB.png").apply {
                writeBytes(pngBytes)
                setLastModified(fixedEpoch - 1_000L)
            }
            PastedImageHelper.prunePastedCacheDir(
                dir = dir,
                nowEpochMs = fixedEpoch,
                maxFiles = 2,
                ttlMs = PastedImageHelper.PASTED_FILE_TTL_MS
            )
            assertFalse(staleTmp.exists())
            assertFalse(expiredFile.exists())
            assertTrue(recentB.exists())
            val remaining = dir.listFiles()?.filter { it.isFile }.orEmpty()
            assertTrue("Expected at most 2 surviving cached files, got ${remaining.size}", remaining.size <= 2)
            assertFalse(recentA.exists() && cached.file.exists() && remaining.size > 2)
        } finally {
            tmpCache.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // 2. TPS & Cache Analytics Math, Accumulator, & Room v4 Persistence (#61)
    // -------------------------------------------------------------------------

    @Test
    fun `TurnMetrics computes exact Gemini-style and Anthropic-style cache hit percentages`() {
        // Gemini-style: input_tokens (11250) includes cached_read_tokens (9200), total = 11570
        val gemini = TurnMetrics.computeCacheStats(
            inputTokens = 11_250L,
            outputTokens = 320L,
            cachedReadTokens = 9_200L,
            cachedWriteTokens = 0L,
            totalTokens = 11_570L
        )
        assertEquals(11_250L, gemini.promptTotal)
        assertEquals(2_050L, gemini.uncachedInputTokens)
        assertEquals(81.8, gemini.cacheHitPercent, 0.05)
        assertEquals(9_200L, gemini.cacheSavedTokens)

        // Anthropic-style: input_tokens (2050) excludes cached_read (9200) and cached_write (1100), total = 12670
        val anthropic = TurnMetrics.computeCacheStats(
            inputTokens = 2_050L,
            outputTokens = 320L,
            cachedReadTokens = 9_200L,
            cachedWriteTokens = 1_100L,
            totalTokens = 12_670L
        )
        assertEquals(12_350L, anthropic.promptTotal)
        assertEquals(2_050L, anthropic.uncachedInputTokens)
        assertEquals(74.5, anthropic.cacheHitPercent, 0.05)
        assertEquals(9_200L, anthropic.cacheSavedTokens)

        // Zero cache hit
        val zeroCache = TurnMetrics.computeCacheStats(
            inputTokens = 4_000L,
            outputTokens = 500L,
            cachedReadTokens = 0L,
            cachedWriteTokens = 0L,
            totalTokens = 4_500L
        )
        assertEquals(4_000L, zeroCache.promptTotal)
        assertEquals(4_000L, zeroCache.uncachedInputTokens)
        assertEquals(0.0, zeroCache.cacheHitPercent, 0.001)
    }

    @Test
    fun `TurnMetrics formatting, fallback computation, and SessionMetrics accumulation`() {
        val usage = ContextUsage(
            inputTokens = 10_000L,
            outputTokens = 400L,
            thoughtTokens = 120L,
            cachedReadTokens = 8_000L,
            cachedWriteTokens = 0L,
            totalTokens = 10_400L
        )
        val turn1 = TurnMetrics.fromUsageFallback(usage = usage, durationMs = 5_000L, ttftMs = 1_000L)
        assertEquals(4_000L, turn1.generationMs)
        assertEquals(80.0, turn1.tps, 0.01)
        assertEquals(100.0, turn1.generationTps, 0.01)
        assertEquals(80.0, turn1.cacheHitPercent, 0.05)
        assertEquals(2_000L, turn1.uncachedInputTokens)
        assertTrue(turn1.formatCompactSummary().contains("100.0 tok/s"))
        assertTrue(turn1.formatCompactSummary().contains("80.0%"))
        assertTrue(turn1.formatCompactSummary().contains("5.0s"))
        assertTrue(turn1.formatDetailBreakdown().contains("首字 1.0s"))
        assertTrue(turn1.formatDetailBreakdown().contains("缓存读 8K"))

        assertEquals("650ms", TurnMetrics.formatDurationMs(650L))
        assertEquals("1m 15s", TurnMetrics.formatDurationMs(75_000L))
        assertTrue(TurnMetrics.estimateTokensFromText("你好世界 Hello world") >= 4L)

        val turn2 = TurnMetrics(
            durationMs = 3_000L,
            ttftMs = 500L,
            generationMs = 2_500L,
            inputTokens = 6_000L,
            outputTokens = 250L,
            cachedReadTokens = 4_500L,
            uncachedInputTokens = 1_500L,
            totalTokens = 6_250L,
            tps = 83.33,
            generationTps = 100.0,
            cacheHitPercent = 75.0,
            cacheSavedTokens = 4_500L
        )
        val cumulative = SessionMetrics().accumulateTurn(turn1).accumulateTurn(turn2)
        assertEquals(2, cumulative.turnCount)
        assertEquals(650L, cumulative.totalOutputTokens)
        assertEquals(12_500L, cumulative.totalCachedReadTokens)
        assertEquals(3_500L, cumulative.totalUncachedInputTokens)
        assertEquals(100.0, cumulative.effectiveAvgTps, 0.1)
        assertEquals(500L, cumulative.lastTtftMs)
        // 12500 / (12500 + 3500) = 78.125% -> 78.1%
        assertEquals(78.1, cumulative.effectiveCacheHitPercent, 0.05)
    }

    @Test
    fun `SessionMetrics pairs sampled tokens and durations and normalizes cache per turn`() {
        val gemini = TurnMetrics.fromUsageFallback(
            ContextUsage(
                inputTokens = 1_000L,
                outputTokens = 100L,
                cachedReadTokens = 900L,
                cachedWriteTokens = 500L,
                totalTokens = 1_100L
            ),
            durationMs = 1_000L
        )
        val anthropic = TurnMetrics.fromUsageFallback(
            ContextUsage(
                inputTokens = 100L,
                thoughtTokens = 100L,
                cachedReadTokens = 100L,
                cachedWriteTokens = 100L,
                totalTokens = 400L
            ),
            durationMs = 1_000L
        ).copy(generationMs = 0L, generationTps = 0.0)
        val unknown = TurnMetrics(durationMs = 9_000L, generationMs = 6_000L, hasUsage = false)

        val metrics = SessionMetrics().accumulateTurn(gemini).accumulateTurn(anthropic).accumulateTurn(unknown)
        assertEquals(3, metrics.turnCount)
        assertEquals(11_000L, metrics.totalDurationMs)
        assertEquals(100.0, metrics.avgTps, 0.01)
        assertEquals(100.0, metrics.avgGenerationTps, 0.01)
        assertEquals(100.0, metrics.lastTps, 0.01)
        assertEquals(76.9, metrics.effectiveCacheHitPercent, 0.01)
        assertEquals(1_300L, metrics.samples!!.promptTokens)
    }

    @Test
    fun `ChatEventAccumulator attaches turn_metrics to AgentMessage and tracks session_metrics including usage fallback`() {
        val events = listOf(
            EventEnvelope(
                seq = 1,
                ts = "2026-12-01T16:00:00Z",
                sessionId = "s1",
                type = EventType.TURN_STARTED,
                payload = jsonObj("""{"turn_id":"t1","user_message":{"text":"Analyze cache"}}""")
            ),
            EventEnvelope(
                seq = 2,
                ts = "2026-12-01T16:00:01Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"message_chunk","text":"Cache hit ratio is healthy."}""")
            ),
            EventEnvelope(
                seq = 3,
                ts = "2026-12-01T16:00:03Z",
                sessionId = "s1",
                type = EventType.TURN_COMPLETED,
                payload = jsonObj(
                    """
                    {
                      "turn_id": "t1",
                      "stop_reason": "end_turn",
                      "turn_metrics": {
                        "duration_ms": 4200,
                        "ttft_ms": 620,
                        "generation_ms": 3580,
                        "input_tokens": 12000,
                        "output_tokens": 240,
                        "cached_read_tokens": 9600,
                        "uncached_input_tokens": 2400,
                        "total_tokens": 12240,
                        "tps": 57.14,
                        "generation_tps": 67.04,
                        "cache_hit_percent": 80.0,
                        "cache_saved_tokens": 9600
                      },
                      "session_metrics": {
                        "turn_count": 1,
                        "total_input_tokens": 12000,
                        "total_output_tokens": 240,
                        "total_cached_read_tokens": 9600,
                        "total_uncached_input_tokens": 2400,
                        "total_tokens": 12240,
                        "last_generation_tps": 67.04,
                        "avg_generation_tps": 67.04,
                        "last_ttft_ms": 620,
                        "cache_hit_percent": 80.0
                      }
                    }
                    """.trimIndent()
                )
            )
        )

        val timeline = ChatEventAccumulator.accumulate(events)
        val agentMsg = timeline.items.filterIsInstance<ChatItem.AgentMessage>().single()
        assertFalse(agentMsg.isStreaming)
        assertNotNull(agentMsg.turnMetrics)
        assertEquals(67.04, agentMsg.turnMetrics!!.effectiveTps, 0.01)
        assertEquals(80.0, agentMsg.turnMetrics!!.effectiveCacheHitPercent, 0.01)
        assertNotNull(timeline.latestSessionMetrics)
        assertEquals(1, timeline.latestSessionMetrics!!.turnCount)
        assertEquals(9600L, timeline.latestSessionMetrics!!.totalCachedReadTokens)

        // Incremental accumulator fallback when older bridge only emits `usage` without `turn_metrics`
        val inc = IncrementalChatAccumulator()
        inc.append(
            EventEnvelope(
                seq = 10,
                ts = "2026-12-01T16:05:00Z",
                sessionId = "s2",
                type = EventType.TURN_STARTED,
                payload = jsonObj("""{"turn_id":"t2","user_message":{"text":"Legacy turn"}}""")
            )
        )
        inc.append(
            EventEnvelope(
                seq = 11,
                ts = "2026-12-01T16:05:01Z",
                sessionId = "s2",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"message_chunk","text":"Legacy reply"}""")
            )
        )
        inc.append(
            EventEnvelope(
                seq = 12,
                ts = "2026-12-01T16:05:04Z",
                sessionId = "s2",
                type = EventType.TURN_COMPLETED,
                payload = jsonObj(
                    """
                    {
                      "turn_id": "t2",
                      "usage": {
                        "input_tokens": 5000,
                        "output_tokens": 200,
                        "cached_read_tokens": 4000,
                        "total_tokens": 5200
                      }
                    }
                    """.trimIndent()
                )
            )
        )
        val fallbackSnapshot = inc.snapshot()
        val fallbackMsg = fallbackSnapshot.items.filterIsInstance<ChatItem.AgentMessage>().single()
        assertNotNull(fallbackMsg.turnMetrics)
        assertEquals(80.0, fallbackMsg.turnMetrics!!.effectiveCacheHitPercent, 0.05)
        assertNotNull(fallbackSnapshot.latestSessionMetrics)
        assertEquals(1, fallbackSnapshot.latestSessionMetrics!!.turnCount)
        assertEquals(4000L, fallbackSnapshot.latestSessionMetrics!!.totalCachedReadTokens)
    }

    @Test
    fun `SessionEntity Room v4 mapping preserves metrics and autoApproveAll and MIGRATION_3_4 targets v3 to v4`() {
        assertEquals(3, AgyDatabase.MIGRATION_3_4.startVersion)
        assertEquals(4, AgyDatabase.MIGRATION_3_4.endVersion)

        val summary = SessionSummary(
            sessionId = "sess_v4",
            projectId = "proj_1",
            title = "V4 Persistence",
            mode = "bypass",
            autoApproveAll = true,
            metrics = SessionMetrics(
                turnCount = 3,
                totalOutputTokens = 980L,
                totalCachedReadTokens = 18_500L,
                totalUncachedInputTokens = 4_200L,
                lastGenerationTps = 72.5,
                avgGenerationTps = 68.4,
                lastTtftMs = 430L,
                cacheHitPercent = 81.5
            )
        )
        val entity = SessionEntity.fromDomain("srv_1", summary)
        assertTrue(entity.autoApproveAll)
        assertTrue(entity.metricsJson.contains("18500"))

        val restored = entity.toDomain()
        assertTrue(restored.autoApproveAll)
        assertNotNull(restored.metrics)
        assertEquals(3, restored.metrics!!.turnCount)
        assertEquals(72.5, restored.metrics!!.effectiveLastTps, 0.01)
        assertEquals(81.5, restored.metrics!!.effectiveCacheHitPercent, 0.01)
    }

    // -------------------------------------------------------------------------
    // 3. BridgeRestClient: System Permissions & auto_approve_all Config (#67)
    // -------------------------------------------------------------------------

    @Test
    fun `BridgeRestClient supports GET and PUT system permissions and auto_approve_all session config`(): Unit = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"auto_approve_all": true}""")
        )
        val fetched = restClient.getSystemPermissions(baseUrl, "tok_test")
        val req1 = server.takeRequest()
        assertEquals("GET", req1.method)
        assertEquals("/api/v1/system/permissions", req1.path)
        assertTrue(fetched.autoApproveAll)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"auto_approve_all": false}""")
        )
        val updated = restClient.updateSystemPermissions(baseUrl, "tok_test", autoApproveAll = false)
        val req2 = server.takeRequest()
        assertEquals("PUT", req2.method)
        assertEquals("/api/v1/system/permissions", req2.path)
        assertTrue(req2.body.readUtf8().contains(""""auto_approve_all":false"""))
        assertFalse(updated.autoApproveAll)

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"session_id":"sess_1","auto_approve_all":true,"modes":{"currentModeId":"bypass","availableModes":[]}}""")
        )
        restClient.patchSessionConfig(
            baseUrl = baseUrl,
            token = "tok_test",
            sessionId = "sess_1",
            request = PatchSessionConfigRequest(mode = "bypass", autoApproveAll = true)
        )
        val req3 = server.takeRequest()
        assertEquals("PATCH", req3.method)
        assertEquals("/api/v1/sessions/sess_1/config", req3.path)
        val patchBody = req3.body.readUtf8()
        assertTrue(patchBody.contains(""""mode":"bypass""""))
        assertTrue(patchBody.contains(""""auto_approve_all":true"""))
    }

    // -------------------------------------------------------------------------
    // 4. Swarm Member Alias Decoding & ViewModel Integration (#56 + #67)
    // -------------------------------------------------------------------------

    @Test
    fun `SwarmMember decodes conversation_id and session_id aliases for historical killed workers`() {
        val m1 = AgyJson.decodeFromString(
            SwarmMember.serializer(),
            """{"name":"paste-fix","state":"killed","conversation_id":"conv-killed-01","model":"gemini-2.5-pro"}"""
        )
        assertEquals("conv-killed-01", m1.conversationId)
        assertEquals("killed", m1.state)

        val m2 = AgyJson.decodeFromString(
            SwarmMember.serializer(),
            """{"name":"verifier","state":"completed","session_id":"sess-done-02"}"""
        )
        assertEquals("sess-done-02", m2.conversationId)
    }

    @Test
    fun `AgyMainViewModel stages pasted images in active and draft modes and sends draft image cleanly`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val fakeRepo = V042FakeRepository()
            val srv = ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://127.0.0.1:8787", isOnline = true)
            fakeRepo.serversFlow.value = listOf(srv)
            fakeRepo.projectsByServer["srv_1"] = MutableStateFlow(
                listOf(ProjectSummary(id = "proj_1", name = "Agy", path = "C:\\dev\\agy"))
            )
            fakeRepo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_active", projectId = "proj_1", title = "Active Chat"))
            )

            val vm = AgyMainViewModel(fakeRepo)
            advanceUntilIdle()
            assertEquals("sess_active", vm.uiState.value.activeSessionId)

            // Active session: stage pasted image URI
            vm.stageAttachmentUri("content://com.agymobile.fileprovider/pasted_attachments/pasted-1.png")
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.stagedAttachments.size)
            assertEquals("pasted-1.png", vm.uiState.value.stagedAttachments.first().filename)
            assertEquals("image/png", vm.uiState.value.stagedAttachments.first().mimeType)

            // Enter zero-session Draft mode -> stage another pasted image -> send with empty text!
            vm.startNewDraft()
            advanceUntilIdle()
            assertNull(vm.uiState.value.activeSessionId)
            assertTrue(vm.uiState.value.stagedAttachments.isEmpty())

            vm.stageAttachmentUri("content://com.agymobile.fileprovider/pasted_attachments/pasted-draft.webp")
            advanceUntilIdle()
            assertEquals(1, vm.uiState.value.stagedAttachments.size)

            vm.sendPrompt("")
            advanceUntilIdle()

            // Draft auto-created a session, uploaded the pasted image, and sent prompt with its attachment ID
            assertNotNull(vm.uiState.value.activeSessionId)
            assertNotEquals("sess_active", vm.uiState.value.activeSessionId)
            assertEquals(1, fakeRepo.uploadedAttachments.size)
            assertEquals("pasted-draft.webp", fakeRepo.uploadedAttachments.first().filename)
            assertEquals(listOf(listOf("att_1")), fakeRepo.sentAttachmentIdBatches)
            assertTrue(vm.uiState.value.stagedAttachments.isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel opens historical killed Swarm worker session and returns to parent`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val fakeRepo = V042FakeRepository()
            fakeRepo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://127.0.0.1:8787", isOnline = true)
            )
            fakeRepo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_parent", projectId = "proj_1", title = "Coordinator"))
            )

            val vm = AgyMainViewModel(fakeRepo)
            advanceUntilIdle()
            assertEquals("sess_parent", vm.uiState.value.activeSessionId)

            // Open killed historical swarm worker with whitespace around conversation_id
            vm.openSubagentSession(
                childSessionId = "  conv-worker-killed-99  ",
                displayName = "worker-killed",
                role = "Swarm 成员 (killed)"
            )
            advanceUntilIdle()

            assertEquals("conv-worker-killed-99", vm.uiState.value.activeSessionId)
            assertEquals("sess_parent", vm.uiState.value.parentSessionBreadcrumb?.sessionId)
            assertEquals(listOf("conv-worker-killed-99"), fakeRepo.openedSubagentIds)

            vm.returnToParentSession()
            advanceUntilIdle()
            assertEquals("sess_parent", vm.uiState.value.activeSessionId)
            assertNull(vm.uiState.value.parentSessionBreadcrumb)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `AgyMainViewModel manages per-session Allow-All Bypass and global system permissions with 404 fallback`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val fakeRepo = V042FakeRepository()
            fakeRepo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "New Bridge", baseUrl = "http://127.0.0.1:8787", isOnline = true),
                ServerProfile(id = "srv_old", name = "Legacy Bridge", baseUrl = "http://127.0.0.1:8788", isOnline = true)
            )
            fakeRepo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_1", projectId = "proj_1", title = "Main"))
            )
            fakeRepo.sessionsByServer["srv_old"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_old", projectId = "proj_1", title = "Old"))
            )

            val vm = AgyMainViewModel(fakeRepo)
            advanceUntilIdle()

            // Open a pending permission sheet
            val perm = PendingPermission(
                reqId = "req_1",
                sessionId = "sess_1",
                serverId = "srv_1",
                toolName = "run_command",
                title = "Run shell",
                summary = "pytest",
                commandOrPath = "pytest",
                diffPreview = null,
                riskLevel = RiskLevel.HIGH,
                options = listOf(PermissionOption("allow_once", "Allow once", "allow_once"))
            )
            vm.openPermissionSheet(perm)
            assertNotNull(vm.uiState.value.activePermissionSheet)

            // Switching execution mode to "bypass" automatically sends autoApproveAll = true & dismisses permission sheet
            vm.updateSessionConfig(mode = "bypass")
            advanceUntilIdle()
            assertEquals(Pair("bypass", true), fakeRepo.configUpdates.last())
            assertNull(vm.uiState.value.activePermissionSheet)
            assertEquals("已开启本会话全部允许", vm.uiState.value.snackbarMessage)

            // Switching back to "default" automatically sends autoApproveAll = false
            vm.updateSessionConfig(mode = "default")
            advanceUntilIdle()
            assertEquals(Pair("default", false), fakeRepo.configUpdates.last())

            // Direct one-tap Allow-All from permission banner/sheet
            vm.openPermissionSheet(perm)
            vm.enableSessionAutoApproveAll("sess_1")
            advanceUntilIdle()
            assertEquals(Pair("bypass", true), fakeRepo.configUpdates.last())
            assertNull(vm.uiState.value.activePermissionSheet)

            // Global Allow-All Settings toggle
            vm.loadSystemPermissions()
            advanceUntilIdle()
            assertFalse(vm.uiState.value.globalAutoApproveAll)
            assertFalse(vm.uiState.value.systemPermissionsUnsupported)

            vm.setGlobalAutoApproveAll(true)
            advanceUntilIdle()
            assertTrue(vm.uiState.value.globalAutoApproveAll)
            assertEquals("已开启全局全部允许所有审批", vm.uiState.value.snackbarMessage)

            // Legacy bridge returning 404 sets systemPermissionsUnsupported cleanly
            fakeRepo.simulate404Servers.add("srv_old")
            vm.selectServer("srv_old")
            advanceUntilIdle()
            vm.loadSystemPermissions()
            advanceUntilIdle()
            assertTrue(vm.uiState.value.systemPermissionsUnsupported)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Stage 2 (v0.5.0): Parked Swarm Status, Rewind, Fork/Branches & `/btw`
    // -------------------------------------------------------------------------

    @Test
    fun `ChatEventAccumulator settles dangling tools on parked session_status and resumes on active chunks`() {
        val inc = IncrementalChatAccumulator()
        inc.append(
            EventEnvelope(
                seq = 1,
                ts = "2026-12-01T17:00:00Z",
                sessionId = "s_coord",
                type = EventType.TURN_STARTED,
                payload = jsonObj("""{"turn_id":"t1","user_message":{"text":"Coordinate swarm"}}""")
            )
        )
        inc.append(
            EventEnvelope(
                seq = 2,
                ts = "2026-12-01T17:00:01Z",
                sessionId = "s_coord",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"tool_call","tool_call_id":"tc_wait","tool_name":"swarm_wait","status":"running"}""")
            )
        )
        inc.append(
            EventEnvelope(
                seq = 3,
                ts = "2026-12-01T17:00:02Z",
                sessionId = "s_coord",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"session_status","status":"idle","parked_waiting_subagents":true}""")
            )
        )

        val parkedSnap = inc.snapshot()
        assertEquals("idle", parkedSnap.latestStatusOverride)
        assertTrue(parkedSnap.parkedWaitingSubagents)
        val waitCard = parkedSnap.items.filterIsInstance<ChatItem.ToolCallCard>().single()
        assertEquals(ToolCallStatus.COMPLETED, waitCard.normalizedStatus)

        // When coordinator wakes up and emits new message_chunk, parked flag clears
        inc.append(
            EventEnvelope(
                seq = 4,
                ts = "2026-12-01T17:01:00Z",
                sessionId = "s_coord",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"message_chunk","text":"Workers finished."}""")
            )
        )
        val resumedSnap = inc.snapshot()
        assertFalse(resumedSnap.parkedWaitingSubagents)
        assertEquals("running", resumedSnap.latestStatusOverride)

        // Even without explicit session_status, swarm_wait output "Waiting for a message" settles cleanly
        val fallbackTimeline = ChatEventAccumulator.accumulate(
            listOf(
                EventEnvelope(
                    seq = 10,
                    ts = "2026-12-01T17:05:00Z",
                    sessionId = "s_coord2",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"tool_call","tool_call_id":"tc_w2","tool_name":"swarm_wait","status":"running"}""")
                ),
                EventEnvelope(
                    seq = 11,
                    ts = "2026-12-01T17:05:01Z",
                    sessionId = "s_coord2",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"tool_call_update","tool_call_id":"tc_w2","status":"completed","output":"Waiting for a message after #77"}""")
                )
            )
        )
        assertTrue(fallbackTimeline.parkedWaitingSubagents)
        assertEquals("idle", fallbackTimeline.latestStatusOverride)
    }

    @Test
    fun `SlashCommandMatcher provides built-in btw command and parses btw questions accurately`() {
        val merged = SlashCommandMatcher.withBuiltins(
            listOf(SlashCommandItem(name = "compact", description = "Compact context"))
        )
        assertTrue(merged.any { it.bareName == "btw" })
        val filtered = SlashCommandMatcher.filter(merged, "/b")
        assertEquals(listOf("btw"), filtered.map { it.bareName })

        // Deduplicates if server also includes btw
        val deduped = SlashCommandMatcher.withBuiltins(
            listOf(SlashCommandItem(name = "btw", description = "Server side-question"))
        )
        assertEquals(1, deduped.count { it.bareName == "btw" })
        assertEquals("Server side-question", deduped.first { it.bareName == "btw" }.description)

        assertEquals("Where is auth checked?", SlashCommandMatcher.parseBtwQuestion("/btw Where is auth checked?"))
        assertEquals("multi\nline", SlashCommandMatcher.parseBtwQuestion("  /BTW   multi\nline  "))
        assertEquals("", SlashCommandMatcher.parseBtwQuestion("/btw"))
        assertNull(SlashCommandMatcher.parseBtwQuestion("/btw2 not btw"))
        assertNull(SlashCommandMatcher.parseBtwQuestion("normal message"))
    }

    @Test
    fun `SessionEntity Room v4 preserves branch metadata fields`() {
        val branchSummary = SessionSummary(
            sessionId = "sess_branch_2",
            projectId = "proj_1",
            title = "Explore Alt Fix",
            parentSessionId = "sess_root",
            branchFromSeq = 42L,
            branchLabel = "Alt Fix"
        )
        assertTrue(branchSummary.isBranch)
        val restored = SessionEntity.fromDomain("srv_1", branchSummary).toDomain()
        assertEquals("sess_root", restored.parentSessionId)
        assertEquals(42L, restored.branchFromSeq)
        assertEquals("Alt Fix", restored.branchLabel)
        assertTrue(restored.isBranch)
    }

    @Test
    fun `BridgeRestClient supports Stage 2 queue-send, cancel, rewind, fork, branches, and btw endpoints`(): Unit = runBlocking {
        // 1. POST /queue/{queue_id}/send
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"turn_id":"t_sent","accepted":true,"queued":false}"""))
        val sendNow = restClient.sendQueuedPromptNow(baseUrl, "tok", "sess_1", "q_9")
        val r1 = server.takeRequest()
        assertEquals("POST", r1.method)
        assertEquals("/api/v1/sessions/sess_1/queue/q_9/send", r1.path)
        assertEquals("t_sent", sendNow.turnId)

        // 2. POST /cancel returning last_user_message
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"cancelled":true,"last_user_message":"Fix race"}"""))
        val cancelResp = restClient.cancelTurn(baseUrl, "tok", "sess_1", CancelSessionRequest(clearQueue = false, dispatchQueued = true))
        val r2 = server.takeRequest()
        assertEquals("POST", r2.method)
        assertEquals("/api/v1/sessions/sess_1/cancel", r2.path)
        assertEquals("Fix race", cancelResp.lastUserMessage)

        // 3. POST /rewind
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"rewound_to_seq":15,"rewind_event_seq":24,"restored_text":"Original msg","turn_id":"t_edit"}"""))
        val rewindResp = restClient.rewindSession(
            baseUrl,
            "tok",
            "sess_1",
            RewindSessionRequest(targetSeq = 15L, editText = "Edited msg")
        )
        val r3 = server.takeRequest()
        assertEquals("POST", r3.method)
        assertEquals("/api/v1/sessions/sess_1/rewind", r3.path)
        val r3Body = r3.body.readUtf8()
        assertTrue(r3Body.contains(""""target_seq":15"""))
        assertTrue(r3Body.contains(""""edit_text":"Edited msg""""))
        assertEquals(15L, rewindResp.rewoundToSeq)
        assertEquals(24L, rewindResp.rewindEventSeq)
        assertEquals("Original msg", rewindResp.restoredText)

        // 4. POST /fork
        server.enqueue(
            MockResponse().setResponseCode(201).setBody(
                """{"session":{"session_id":"sess_b2","project_id":"p1","title":"Branch 2","parent_session_id":"sess_1","branch_from_seq":18,"branch_label":"Try B"},"branch_from_seq":18}"""
            )
        )
        val forkResp = restClient.forkSession(baseUrl, "tok", "sess_1", ForkSessionRequest(upToSeq = 18L, branchLabel = "Try B"))
        val r4 = server.takeRequest()
        assertEquals("POST", r4.method)
        assertEquals("/api/v1/sessions/sess_1/fork", r4.path)
        assertEquals("sess_b2", forkResp.session.sessionId)
        assertEquals("sess_1", forkResp.session.parentSessionId)
        assertEquals(18L, forkResp.branchFromSeq)

        // 5. GET /branches
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"root_session_id":"sess_1","current_session_id":"sess_b2","branches":[{"session_id":"sess_1","title":"Root"},{"session_id":"sess_b2","title":"Branch 2","parent_session_id":"sess_1","branch_from_seq":18}]}"""
            )
        )
        val branchesResp = restClient.listSessionBranches(baseUrl, "tok", "sess_b2")
        val r5 = server.takeRequest()
        assertEquals("GET", r5.method)
        assertEquals("/api/v1/sessions/sess_b2/branches", r5.path)
        assertEquals("sess_1", branchesResp.rootSessionId)
        assertEquals(2, branchesResp.branches.size)

        // 6. POST /btw
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"question":"What is timeout?","answer":"30 seconds.","duration_ms":1450}"""
            )
        )
        val btwResp = restClient.askSessionBtw(baseUrl, "tok", "sess_1", "What is timeout?")
        val r6 = server.takeRequest()
        assertEquals("POST", r6.method)
        assertEquals("/api/v1/sessions/sess_1/btw", r6.path)
        assertEquals("30 seconds.", btwResp.answer)
        assertEquals(1450L, btwResp.durationMs)
    }

    @Test
    fun `AgyMainViewModel supports queue send-now, rewind-to-input, edit-resend, fork branches, and btw side-question`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val fakeRepo = V042FakeRepository()
            fakeRepo.serversFlow.value = listOf(
                ServerProfile(id = "srv_1", name = "DevBox", baseUrl = "http://127.0.0.1:8787", isOnline = true)
            )
            fakeRepo.sessionsByServer["srv_1"] = MutableStateFlow(
                listOf(SessionSummary(sessionId = "sess_root", projectId = "proj_1", title = "Main Session"))
            )

            val vm = AgyMainViewModel(fakeRepo)
            advanceUntilIdle()
            assertEquals("sess_root", vm.uiState.value.activeSessionId)

            // 1. Send queued prompt immediately
            vm.sendQueuedPromptNow("q_42")
            advanceUntilIdle()
            assertEquals(listOf("q_42"), fakeRepo.sentQueuedIds)

            // 2. Rewind to input restores original text into composerText
            vm.rewindSession(targetSeq = 12L, editText = null)
            advanceUntilIdle()
            assertEquals(listOf(12L to null), fakeRepo.rewindCalls)
            assertEquals("Restored text from seq 12", vm.uiState.value.composerText)

            // 3. Edit & Resend submits edited text
            vm.updateComposerText("")
            vm.rewindSession(targetSeq = 12L, editText = "Improved prompt")
            advanceUntilIdle()
            assertEquals(12L to "Improved prompt", fakeRepo.rewindCalls.last())
            assertEquals("", vm.uiState.value.composerText)

            // 4. `/btw` interception runs side-question WITHOUT calling sendPrompt on main chat
            vm.sendPrompt("/btw What port does bridge use?", mode = PromptMode.AUTO)
            advanceUntilIdle()
            assertTrue(fakeRepo.sentPromptTexts.isEmpty())
            assertNotNull(vm.uiState.value.btwCard)
            assertFalse(vm.uiState.value.btwCard!!.isLoading)
            assertEquals("Answer for: What port does bridge use?", vm.uiState.value.btwCard!!.answer)

            // Promoting `/btw` dismisses floating card and sends to main chat
            vm.promoteBtwToMainChat()
            advanceUntilIdle()
            assertNull(vm.uiState.value.btwCard)
            assertEquals(listOf("What port does bridge use?"), fakeRepo.sentPromptTexts)

            // 5. Fork switches to new branch and loads branch tree
            vm.forkSession(upToSeq = 20L, branchLabel = "Alt")
            advanceUntilIdle()
            assertEquals("sess_fork_1", vm.uiState.value.activeSessionId)
            assertTrue(vm.uiState.value.hasBranchTree)
            assertEquals(2, vm.uiState.value.sessionBranches.size)
        } finally {
            Dispatchers.resetMain()
        }
    }

    // -------------------------------------------------------------------------
    // Deterministic Fake Repository for v0.4.2 ViewModel Tests
    // -------------------------------------------------------------------------

    private class V042FakeRepository : AgyRepositoryContract {
        val serversFlow = MutableStateFlow<List<ServerProfile>>(emptyList())
        val connectionStatesFlow = MutableStateFlow<Map<String, ConnectionState>>(emptyMap())
        val authBannersFlow = MutableStateFlow<Map<String, String?>>(emptyMap())
        val pendingPermissionsFlow = MutableStateFlow<List<PendingPermission>>(emptyList())
        val globalRunningFlow = MutableStateFlow(0)
        val hideLowRiskFlow = MutableStateFlow(true)
        val proxyStatusesFlow = MutableStateFlow<Map<String, ProxyStatus?>>(emptyMap())
        val serverPlatformsFlow = MutableStateFlow<Map<String, String>>(emptyMap())
        val lastConnectedServerIdFlow = MutableStateFlow<String?>(null)
        val recentSessionConfigsFlow = MutableStateFlow<Map<String, RecentSessionConfig>>(emptyMap())

        val projectsByServer = mutableMapOf<String, MutableStateFlow<List<ProjectSummary>>>()
        val sessionsByServer = mutableMapOf<String, MutableStateFlow<List<SessionSummary>>>()
        val simulate404Servers = mutableSetOf<String>()

        val uploadedAttachments = mutableListOf<PendingAttachment>()
        val sentAttachmentIdBatches = mutableListOf<List<String>>()
        val sentPromptTexts = mutableListOf<String>()
        val sentQueuedIds = mutableListOf<String>()
        val rewindCalls = mutableListOf<Pair<Long, String?>>()
        val openedSubagentIds = mutableListOf<String>()
        val configUpdates = mutableListOf<Pair<String?, Boolean?>>()
        var globalAutoApproveAllState = false
        private var createdCounter = 0
        private var forkCounter = 0
        private var uploadCounter = 0

        override val servers: Flow<List<ServerProfile>> = serversFlow
        override val connectionStates: StateFlow<Map<String, ConnectionState>> = connectionStatesFlow.asStateFlow()
        override val authBanners: StateFlow<Map<String, String?>> = authBannersFlow.asStateFlow()
        override val allPendingPermissions: StateFlow<List<PendingPermission>> = pendingPermissionsFlow.asStateFlow()
        override val globalRunningCount: StateFlow<Int> = globalRunningFlow.asStateFlow()
        override val hideLowRiskOnLockscreen: StateFlow<Boolean> = hideLowRiskFlow.asStateFlow()
        override val proxyStatuses: StateFlow<Map<String, ProxyStatus?>> = proxyStatusesFlow.asStateFlow()
        override val serverPlatforms: StateFlow<Map<String, String>> = serverPlatformsFlow.asStateFlow()
        override val lastConnectedServerId: StateFlow<String?> = lastConnectedServerIdFlow.asStateFlow()
        override val recentSessionConfigs: StateFlow<Map<String, RecentSessionConfig>> =
            recentSessionConfigsFlow.asStateFlow()

        private fun check404(serverId: String) {
            if (serverId in simulate404Servers) {
                throw BridgeApiException(404, ApiErrorCode.NOT_FOUND, "not found")
            }
        }

        override fun observeProjects(serverId: String): Flow<List<ProjectSummary>> =
            projectsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }

        override fun observeSessions(serverId: String): Flow<List<SessionSummary>> =
            sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }

        override fun observeChatItems(serverId: String, sessionId: String): Flow<List<ChatItem>> =
            MutableStateFlow(emptyList())

        override fun observeSessionConfig(serverId: String, sessionId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()

        override fun observeServerDraftConfig(serverId: String): StateFlow<SessionConfigOptions> =
            MutableStateFlow(SessionConfigOptions()).asStateFlow()

        override fun observeSessionCommands(serverId: String, sessionId: String): StateFlow<List<SlashCommandItem>> =
            MutableStateFlow(emptyList<SlashCommandItem>()).asStateFlow()

        override fun observeAgentActivity(serverId: String, sessionId: String): Flow<AgentActivity?> =
            MutableStateFlow(null)

        override fun observeQueuedPrompts(serverId: String, sessionId: String): StateFlow<List<QueuedPromptItem>> =
            MutableStateFlow(emptyList<QueuedPromptItem>()).asStateFlow()

        override suspend fun startMonitoringAllServers() = Unit
        override suspend fun connectServer(serverId: String) = Unit
        override suspend fun reconnectServerNow(serverId: String) = Unit
        override suspend fun refreshServer(serverId: String) = Unit
        override suspend fun markServerConnected(serverId: String, connectedAt: Long) {
            lastConnectedServerIdFlow.value = serverId
        }
        override fun saveRecentSessionConfig(serverId: String, model: String?, thinkingLevel: String?) = Unit
        override suspend fun pairServerFromUri(rawUri: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun pairServerManual(name: String, baseUrl: String, token: String): Result<ServerProfile> =
            Result.failure(UnsupportedOperationException())

        override suspend fun removeServer(serverId: String) = Unit

        override suspend fun createSession(
            serverId: String,
            projectId: String?,
            sandbox: Boolean,
            title: String?
        ): Result<SessionSummary> {
            createdCounter += 1
            val sess = SessionSummary(
                sessionId = "sess_created_$createdCounter",
                projectId = projectId.orEmpty(),
                title = title ?: "Created $createdCounter"
            )
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            flow.value = listOf(sess) + flow.value
            return Result.success(sess)
        }

        override suspend fun activateSession(serverId: String, sessionId: String): Result<SessionConfigOptions> =
            Result.success(SessionConfigOptions())

        override suspend fun openSubagentSession(
            serverId: String,
            parentSessionId: String,
            childSessionId: String,
            displayName: String,
            role: String
        ): Result<SessionSummary> {
            openedSubagentIds.add(childSessionId)
            val sess = SessionSummary(
                sessionId = childSessionId,
                title = displayName
            )
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            if (flow.value.none { it.sessionId == childSessionId }) {
                flow.value = listOf(sess) + flow.value
            }
            return Result.success(sess)
        }

        override suspend fun syncSessionEvents(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)
        override suspend fun refreshSessionActivity(serverId: String, sessionId: String): Result<SessionActivityResponse> =
            Result.success(SessionActivityResponse())

        override suspend fun deleteSession(serverId: String, sessionId: String): Result<Unit> = Result.success(Unit)

        override suspend fun updateSessionConfig(
            serverId: String,
            sessionId: String,
            model: String?,
            thinkingLevel: String?,
            mode: String?,
            autoApproveAll: Boolean?
        ): Result<SessionConfigOptions> {
            configUpdates.add(mode to autoApproveAll)
            return Result.success(SessionConfigOptions(currentModeId = mode))
        }

        override suspend fun resolveAttachmentMetadata(uriString: String): Result<PendingAttachment> {
            val filename = uriString.substringAfterLast('/').ifBlank { "pasted-image.png" }
            val mime = PastedImageHelper.normalizeImageMimeType(null, filename = filename) ?: "image/png"
            return Result.success(
                PendingAttachment(
                    localId = "local_${filename}",
                    uriString = uriString,
                    filename = filename,
                    mimeType = mime,
                    sizeBytes = 2048L
                )
            )
        }

        override suspend fun uploadAttachment(
            serverId: String,
            sessionId: String,
            attachment: PendingAttachment
        ): Result<AttachmentUploadResult> {
            uploadCounter += 1
            uploadedAttachments.add(attachment)
            return Result.success(
                AttachmentUploadResult(
                    attachmentId = "att_$uploadCounter",
                    filename = attachment.filename,
                    mimeType = attachment.mimeType,
                    size = attachment.sizeBytes,
                    kind = "image"
                )
            )
        }

        override suspend fun loadAttachmentPreview(
            serverId: String,
            sessionId: String,
            attachment: AttachmentSummary
        ): AttachmentPreviewState = AttachmentPreviewState.Error(attachment.filename, "unsupported")

        override suspend fun loadPendingAttachmentPreview(pending: PendingAttachment): AttachmentPreviewState =
            AttachmentPreviewState.Error(pending.filename, "unsupported")

        override suspend fun ensureCachedAttachmentFile(
            serverId: String,
            sessionId: String,
            attachment: AttachmentSummary
        ): String? = null

        override fun createShareableUriForFile(filePath: String): Uri? = null

        override suspend fun sendPrompt(
            serverId: String,
            sessionId: String,
            text: String,
            attachmentIds: List<String>,
            mode: String,
            attachments: List<AttachmentSummary>
        ): Result<PromptResponse> {
            sentPromptTexts.add(text)
            sentAttachmentIdBatches.add(attachmentIds)
            return Result.success(PromptResponse())
        }

        override suspend fun cancelQueuedPrompt(serverId: String, sessionId: String, queueId: String): Result<Unit> =
            Result.success(Unit)

        override suspend fun sendQueuedPromptNow(
            serverId: String,
            sessionId: String,
            queueId: String
        ): Result<PromptResponse> {
            sentQueuedIds.add(queueId)
            return Result.success(PromptResponse(turnId = "turn_now_$queueId", accepted = true, queued = false))
        }

        override suspend fun cancelTurn(
            serverId: String,
            sessionId: String,
            clearQueue: Boolean?,
            dispatchQueued: Boolean?
        ): Result<CancelSessionResponse> = Result.success(CancelSessionResponse(cancelled = true))

        override suspend fun rewindSession(
            serverId: String,
            sessionId: String,
            targetSeq: Long,
            editText: String?,
            attachmentIds: List<String>
        ): Result<RewindSessionResponse> {
            rewindCalls.add(targetSeq to editText)
            return Result.success(
                RewindSessionResponse(
                    rewoundToSeq = targetSeq,
                    restoredText = "Restored text from seq $targetSeq",
                    turnId = if (!editText.isNullOrBlank()) "turn_edit_$targetSeq" else ""
                )
            )
        }

        override suspend fun forkSession(
            serverId: String,
            sessionId: String,
            upToSeq: Long?,
            title: String?,
            branchLabel: String?,
            initialPrompt: String?
        ): Result<ForkSessionResponse> {
            forkCounter += 1
            val forked = SessionSummary(
                sessionId = "sess_fork_$forkCounter",
                projectId = "proj_1",
                title = title ?: "Branch $forkCounter",
                parentSessionId = sessionId,
                branchFromSeq = upToSeq ?: 0L,
                branchLabel = branchLabel.orEmpty()
            )
            val flow = sessionsByServer.getOrPut(serverId) { MutableStateFlow(emptyList()) }
            flow.value = listOf(forked) + flow.value
            return Result.success(ForkSessionResponse(session = forked, branchFromSeq = upToSeq ?: 0L))
        }

        override suspend fun listSessionBranches(
            serverId: String,
            sessionId: String
        ): Result<SessionBranchesResponse> {
            val all = sessionsByServer[serverId]?.value.orEmpty()
            return Result.success(
                SessionBranchesResponse(
                    rootSessionId = all.lastOrNull()?.sessionId ?: sessionId,
                    currentSessionId = sessionId,
                    branches = all
                )
            )
        }

        override suspend fun askSessionBtw(
            serverId: String,
            sessionId: String,
            question: String
        ): Result<BtwResponse> = runCatching {
            check404(serverId)
            BtwResponse(
                question = question,
                answer = "Answer for: $question",
                durationMs = 820L
            )
        }

        override suspend fun respondPermission(
            serverId: String,
            reqId: String,
            optionId: String,
            source: String
        ): Result<RespondPermissionResponse> = Result.success(RespondPermissionResponse(reqId = reqId))

        override suspend fun fetchProjectTree(serverId: String, projectId: String, path: String): Result<FileTreeResponse> =
            Result.success(FileTreeResponse())

        override suspend fun fetchProjectFile(serverId: String, projectId: String, path: String): Result<FileContentResponse> =
            Result.success(FileContentResponse())

        override suspend fun fetchGitStatus(serverId: String, projectId: String): Result<GitStatusResponse> =
            Result.success(GitStatusResponse())

        override suspend fun fetchGitDiff(
            serverId: String,
            projectId: String,
            path: String?,
            staged: Boolean
        ): Result<GitDiffResponse> = Result.success(GitDiffResponse())

        override suspend fun fetchGitLog(serverId: String, projectId: String, limit: Int): Result<GitLogResponse> =
            Result.success(GitLogResponse())

        override suspend fun getQuota(serverId: String, refresh: Boolean): Result<QuotaSnapshot> =
            Result.success(QuotaSnapshot())

        override suspend fun getProxyStatus(serverId: String): Result<ProxyStatus> =
            Result.success(ProxyStatus())

        override suspend fun updateProxy(serverId: String, request: UpdateProxyRequest): Result<ProxyStatus> =
            Result.success(ProxyStatus())

        override suspend fun reloadProxy(serverId: String, force: Boolean): Result<ProxyStatus> =
            Result.success(ProxyStatus())

        override suspend fun getSystemPermissions(serverId: String): Result<SystemPermissionsStatus> = runCatching {
            check404(serverId)
            SystemPermissionsStatus(autoApproveAll = globalAutoApproveAllState)
        }

        override suspend fun updateSystemPermissions(
            serverId: String,
            autoApproveAll: Boolean
        ): Result<SystemPermissionsStatus> = runCatching {
            check404(serverId)
            globalAutoApproveAllState = autoApproveAll
            SystemPermissionsStatus(autoApproveAll = globalAutoApproveAllState)
        }

        override suspend fun getSessionCommands(serverId: String, sessionId: String): Result<List<SlashCommandItem>> =
            Result.success(emptyList())

        override suspend fun listMcpServers(serverId: String): Result<McpListResponse> =
            Result.success(McpListResponse())

        override suspend fun addMcpServer(serverId: String, request: AddMcpServerRequest): Result<Unit> =
            Result.success(Unit)

        override suspend fun setMcpServerEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> =
            Result.success(Unit)

        override suspend fun removeMcpServer(serverId: String, name: String): Result<Unit> = Result.success(Unit)

        override suspend fun listPlugins(serverId: String): Result<PluginListResponse> =
            Result.success(PluginListResponse())

        override suspend fun installPlugin(serverId: String, target: String): Result<Unit> = Result.success(Unit)

        override suspend fun setPluginEnabled(serverId: String, name: String, enabled: Boolean): Result<Unit> =
            Result.success(Unit)

        override suspend fun uninstallPlugin(serverId: String, name: String): Result<Unit> = Result.success(Unit)

        override suspend fun listAgents(serverId: String): Result<AgentListResponse> =
            Result.success(AgentListResponse())

        override fun setHideLowRiskOnLockscreen(hide: Boolean) {
            hideLowRiskFlow.value = hide
        }
    }
}
