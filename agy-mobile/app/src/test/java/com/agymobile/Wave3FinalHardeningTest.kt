package com.agymobile

import com.agymobile.data.local.SessionExportFormatter
import com.agymobile.data.repository.AgyRepository
import com.agymobile.data.repository.SessionHistoryState
import com.agymobile.model.AgyJson
import com.agymobile.model.ChatItem
import com.agymobile.model.MarkSessionReadResponse
import com.agymobile.model.SessionSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class Wave3FinalHardeningTest {
    @Test
    fun `matching epochs tolerate REST seq behind live WS and legacy transitions use fallback`() {
        assertFalse(AgyRepository.shouldResetSequenceCursor("E", "E", 101L, 100L))
        assertTrue(AgyRepository.shouldResetSequenceCursor("E", "E2", 101L, 200L))
        assertFalse(AgyRepository.shouldResetSequenceCursor("", "E", 100L, 100L))
        assertFalse(AgyRepository.shouldResetSequenceCursor("E", "", 100L, 100L))
        assertFalse(AgyRepository.shouldResetSequenceCursor("", "E", 0L, 0L))
        assertTrue(AgyRepository.shouldResetSequenceCursor("", "E", 101L, 100L))
        assertTrue(AgyRepository.shouldResetSequenceCursor("E", "", 101L, 100L))
    }

    @Test
    fun `epoch reset invalidates held history response before cache and timeline merge`() = runTest {
        val serverHistory = SessionHistoryState()
        val controllerHistory = SessionHistoryState()
        val durable = mutableListOf("old cached event")
        val visible = mutableListOf("old visible event")
        val captured = serverHistory.mutex.withLock {
            controllerHistory.mutex.withLock { serverHistory.revision to controllerHistory.revision }
        }
        val heldResponse = CompletableDeferred<String>()
        val fetch = async {
            val oldEvent = heldResponse.await()
            serverHistory.mutex.withLock {
                controllerHistory.mutex.withLock {
                    if (serverHistory.isCurrent(captured.first) && controllerHistory.isCurrent(captured.second)) {
                        durable.add(oldEvent)
                        visible.add(oldEvent)
                    }
                }
            }
        }
        runCurrent()
        serverHistory.mutex.withLock {
            serverHistory.invalidate()
            controllerHistory.mutex.withLock {
                controllerHistory.invalidate()
                visible.clear()
            }
            durable.clear()
        }
        heldResponse.complete("pre-reset response")
        fetch.await()
        assertEquals(1L, serverHistory.revision)
        assertEquals(1L, controllerHistory.revision)
        assertTrue(durable.isEmpty())
        assertTrue(visible.isEmpty())
    }

    @Test
    fun `epoch cache clear waits for an already admitted history write`() = runTest {
        val history = SessionHistoryState()
        val durable = mutableListOf<String>()
        val admitted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val merge = async {
            history.mutex.withLock {
                admitted.complete(Unit)
                release.await()
                durable.add("old admitted event")
            }
        }
        admitted.await()
        val reset = async {
            history.mutex.withLock {
                history.invalidate()
                durable.clear()
            }
        }
        runCurrent()
        assertFalse(reset.isCompleted)
        release.complete(Unit)
        merge.await()
        reset.await()
        assertTrue(durable.isEmpty())
    }

    @Test
    fun `old refresh cannot reset back to previous epoch or replace sessions after WS reset`() = runTest {
        val history = SessionHistoryState()
        var epoch = "E"
        val sessions = mutableListOf("old session")
        var reconnects = 0
        val capturedRevision = history.mutex.withLock { history.revision }
        val delayedInfo = CompletableDeferred<String>()
        val refresh = async {
            val staleEpoch = delayedInfo.await()
            history.applyIfCurrent(capturedRevision) {
                if (AgyRepository.shouldResetSequenceCursor(epoch, staleEpoch, 10L, 100L)) {
                    epoch = staleEpoch
                    reconnects++
                }
                sessions.clear()
                sessions.add("stale REST session")
            }
        }
        runCurrent()
        history.mutex.withLock {
            history.invalidate()
            epoch = "E2"
            sessions.clear()
            sessions.add("new WS session")
        }
        delayedInfo.complete("E")
        assertFalse(refresh.await())
        assertEquals("E2", epoch)
        assertEquals(listOf("new WS session"), sessions)
        assertEquals(0, reconnects)
        assertTrue(history.applyIfCurrent(history.revision) { sessions.add("fresh REST session") })
        assertEquals(listOf("new WS session", "fresh REST session"), sessions)
    }

    @Test
    fun `read cursor merge preserves newer unread activity and clears completed attention when caught up`() {
        val existing = MarkSessionReadResponse("s1", 40L, 100L, true, attentionState = "unread_done")
        val delayed = MarkSessionReadResponse("s1", 90L, 90L, false, attentionState = "idle")
        val merged = AgyRepository.mergeSessionReadCursor(existing, delayed)
        assertEquals(100L, merged.latestSeq)
        assertEquals(90L, merged.lastReadSeq)
        assertTrue(merged.hasUnread)
        assertEquals("unread_done", merged.attentionState)
        val caughtUp = AgyRepository.mergeSessionReadCursor(merged, delayed.copy(lastReadSeq = 100L))
        assertFalse(caughtUp.hasUnread)
        assertEquals("idle", caughtUp.attentionState)
        assertEquals("running", AgyRepository.mergeSessionReadCursor(
            existing.copy(attentionState = "running"), delayed.copy(lastReadSeq = 100L)
        ).attentionState)
    }

    @Test
    fun `concurrent read snapshots merge atomically without losing higher watermarks`() {
        val overrides = ConcurrentHashMap<String, MarkSessionReadResponse>()
        val start = CountDownLatch(1)
        val workers = listOf(
            MarkSessionReadResponse("s1", 40L, 100L, true, attentionState = "unread_done"),
            MarkSessionReadResponse("s1", 90L, 90L, false, attentionState = "idle")
        ).map { incoming ->
            thread(start = true) {
                start.await()
                repeat(100) { AgyRepository.mergeSessionReadCursorAtomically(overrides, "srv::s1", incoming) }
            }
        }
        start.countDown()
        workers.forEach { it.join(5_000L); assertFalse(it.isAlive) }
        val merged = overrides.getValue("srv::s1")
        assertEquals(100L, merged.latestSeq)
        assertEquals(90L, merged.lastReadSeq)
        assertTrue(merged.hasUnread)
    }

    @Test
    fun `fallback export redacts URL credentials bearer values and forbidden paths in both formats`() {
        val secret = "http://user:pass" + "word@proxy:8080 Authorization: Bearer secret_tok " +
            "bEaReR standalone_tok ~/.gemini/token.json %USERPROFILE%\\.GEMINI.\\private.json " +
            "/home/user/.gemini/auth.json C:\\Users\\fixture\\.gemini.\\windows.json sub/.gemini/nested.txt"
        val session = SessionSummary(
            sessionId = "s1", projectId = "Bearer project_tok", title = secret,
            cwd = "/safe/workspace", model = "Bearer model_tok", mode = "Bearer mode_tok"
        )
        val items = listOf(
            ChatItem.UserMessage(id = "user", seq = 1L, timestamp = "", text = secret),
            ChatItem.AgentMessage(id = "assistant", seq = 2L, timestamp = "", text = secret),
            ChatItem.ThoughtBlock(id = "thought", seq = 3L, timestamp = "", text = secret),
            ChatItem.ToolCallCard(id = "tool", seq = 4L, timestamp = "", toolCallId = "tool1", toolName = "Bearer tool_tok", title = secret),
            ChatItem.ErrorNotice(id = "error", seq = 5L, timestamp = "", message = secret),
            ChatItem.SystemNotice(id = "system", seq = 6L, timestamp = "", message = secret)
        )
        for (format in listOf("markdown", "json")) {
            val content = SessionExportFormatter.formatLocalFallback("s1", session, items, format).content
            for (value in listOf("password", "secret_tok", "standalone_tok", "project_tok", "model_tok", "mode_tok", "tool_tok", ".gemini", "private.json", "nested.txt", "windows.json")) {
                assertFalse("Leaked $value in $format", content.contains(value, ignoreCase = true))
            }
            assertTrue(content.contains("[REDACTED]"))
            assertTrue(content.contains("[REDACTED_PATH]"))
            assertTrue(content.contains("proxy:8080"))
            assertTrue(content.contains("/safe/workspace"))
            if (format == "json") AgyJson.parseToJsonElement(content)
        }
        assertEquals("Authorization: Bearer [REDACTED]", SessionExportFormatter.redactText("Authorization: Bearer only_token"))
        assertEquals("keep .geminiignore", SessionExportFormatter.redactText("keep .geminiignore"))
        assertEquals("\"[REDACTED_PATH]\"", SessionExportFormatter.redactText("\"C:\\Users\\Fixture User\\.GEMINI. \\private.json\""))
    }

    @Test
    fun `fallback export redacts malformed userinfo through the last literal at sign`() {
        val malformed = "http://user:pass@word@proxy:8080"
        assertEquals("http://[REDACTED]@proxy:8080", SessionExportFormatter.redactText(malformed))
        val session = SessionSummary(sessionId = "s1", title = malformed)
        val items = listOf(ChatItem.AgentMessage(id = "a", seq = 1L, timestamp = "", text = malformed))
        for (format in listOf("markdown", "json")) {
            val content = SessionExportFormatter.formatLocalFallback("s1", session, items, format).content
            assertFalse(content.contains("user"))
            assertFalse(content.contains("pass"))
            assertFalse(content.contains("word@"))
            assertTrue(content.contains("http://[REDACTED]@proxy:8080"))
            if (format == "json") AgyJson.parseToJsonElement(content)
        }
    }
}
