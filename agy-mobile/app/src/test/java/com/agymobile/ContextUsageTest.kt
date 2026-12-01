package com.agymobile

import com.agymobile.data.local.SessionEntity
import com.agymobile.data.repository.ChatEventAccumulator
import com.agymobile.model.AgyJson
import com.agymobile.model.ContextUsage
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.SessionSummary
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextUsageTest {

    private fun jsonObj(raw: String): JsonObject =
        AgyJson.decodeFromString(JsonObject.serializer(), raw)

    @Test
    fun `decodes SessionSummary context_usage JSON schema matching agy-bridge`() {
        val raw = """
            {
              "session_id": "sess_ctx_1",
              "project_id": "agy-mobile",
              "status": "idle",
              "context_usage": {
                "used_tokens": 11283,
                "context_window_size": 1048576,
                "usage_percent": 1.08,
                "input_tokens": 11250,
                "output_tokens": 33,
                "cached_read_tokens": 4096,
                "cached_write_tokens": 512,
                "thought_tokens": 31,
                "total_tokens": 11283,
                "updated_at": "2026-12-02T01:45:00Z"
              }
            }
        """.trimIndent()

        val summary = AgyJson.decodeFromString(SessionSummary.serializer(), raw)
        val usage = summary.contextUsage
        assertNotNull(usage)
        usage!!

        assertEquals(11283L, usage.usedTokens)
        assertEquals(1048576L, usage.contextWindowSize)
        assertEquals(ContextUsage.EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS, usage.effectiveContextWindowSize)
        assertTrue(usage.isCappedFromLargerWindow)
        // Recomputed against effective 512K limit (11283 / 524288 * 100 = 2.15%), never trusting 1M percentage
        assertEquals(2.15, usage.computedPercent, 0.01)
        assertEquals(11250L, usage.inputTokens)
        assertEquals(33L, usage.outputTokens)
        assertEquals(4096L, usage.cachedReadTokens)
        assertEquals(512L, usage.cachedWriteTokens)
        assertEquals(31L, usage.thoughtTokens)
        assertEquals(11283L, usage.totalTokens)
        assertEquals(ContextUsage.EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS - 11283L, usage.remainingTokens)
        assertTrue(usage.hasWindowData)
        assertTrue(usage.hasBreakdownData)

        // Room entity round-trip preserves ContextUsage identically
        val entity = SessionEntity.fromDomain("srv_1", summary)
        val roundTripped = entity.toDomain()
        assertEquals(usage, roundTripped.contextUsage)
    }

    @Test
    fun `merges usage_update window metrics and turn completed token breakdown without wiping fields`() {
        val events = listOf(
            // Step 1: Bridge forwards usage_update (only window occupancy, no breakdown yet)
            EventEnvelope(
                seq = 20,
                ts = "2026-12-02T01:44:50Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj(
                    """
                    {
                      "kind": "usage_update",
                      "used_tokens": 12000,
                      "context_window_size": 200000,
                      "usage_percent": 6.0
                    }
                    """.trimIndent()
                )
            ),
            // Step 2: turn.completed carries token breakdown in nested usage object
            EventEnvelope(
                seq = 21,
                ts = "2026-12-02T01:45:00Z",
                sessionId = "s1",
                type = EventType.TURN_COMPLETED,
                payload = jsonObj(
                    """
                    {
                      "turn_id": "t1",
                      "stop_reason": "end_turn",
                      "usage": {
                        "input_tokens": 11500,
                        "output_tokens": 500,
                        "cached_read_tokens": 2000,
                        "cached_write_tokens": 100,
                        "thought_tokens": 250,
                        "total_tokens": 12000
                      }
                    }
                    """.trimIndent()
                )
            ),
            // Step 3: Next turn's raw ACP usage_update updates used/size while preserving prior breakdown
            EventEnvelope(
                seq = 22,
                ts = "2026-12-02T01:46:00Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj(
                    """
                    {
                      "sessionUpdate": "usage_update",
                      "used": 150000,
                      "size": 200000
                    }
                    """.trimIndent()
                )
            )
        )

        val accumulated = ChatEventAccumulator.accumulate(events)
        val usage = accumulated.latestContextUsage
        assertNotNull(usage)
        usage!!

        assertEquals(150000L, usage.usedTokens)
        assertEquals(200000L, usage.contextWindowSize)
        assertEquals(75.0, usage.computedPercent, 0.01)
        assertEquals(0.75f, usage.fraction, 0.001f)
        assertEquals(50000L, usage.remainingTokens)
        // Token breakdown preserved from step 2
        assertEquals(11500L, usage.inputTokens)
        assertEquals(500L, usage.outputTokens)
        assertEquals(2000L, usage.cachedReadTokens)
        assertEquals(100L, usage.cachedWriteTokens)
        assertEquals(250L, usage.thoughtTokens)
        assertEquals(12000L, usage.totalTokens)
        assertEquals("2026-12-02T01:46:00Z", usage.updatedAt)
    }

    @Test
    fun `clamps overflow percentages and formats token counts cleanly`() {
        val overflow = ContextUsage(usedTokens = 250_000L, contextWindowSize = 200_000L)
        assertEquals(100.0, overflow.computedPercent, 0.001)
        assertEquals(1.0f, overflow.fraction, 0.001f)
        assertEquals(0L, overflow.remainingTokens)

        val empty = ContextUsage()
        assertFalse(empty.hasWindowData)
        assertFalse(empty.hasBreakdownData)
        assertEquals(0.0, empty.computedPercent, 0.001)
        assertEquals(0f, empty.fraction, 0.001f)

        assertEquals("0", ContextUsage.formatTokenCount(0L))
        assertEquals("950", ContextUsage.formatTokenCount(950L))
        assertEquals("1K", ContextUsage.formatTokenCount(1_000L))
        assertEquals("11.3K", ContextUsage.formatTokenCount(11_283L))
        assertEquals("128K", ContextUsage.formatTokenCount(128_000L))
        assertEquals("1M", ContextUsage.formatTokenCount(1_000_000L))
        assertEquals("1.05M", ContextUsage.formatTokenCount(1_048_576L))
        assertEquals("11,283", ContextUsage.formatExactTokenCount(11_283L))
        assertEquals("0%", ContextUsage.formatPercent(0.0))
        assertEquals("1.1%", ContextUsage.formatPercent(1.08))
        assertEquals("78%", ContextUsage.formatPercent(78.4))
        assertEquals("100%", ContextUsage.formatPercent(120.0))
    }

    @Test
    fun `newer turn completed breakdown atomically clears stale non-zero fields from previous turn`() {
        val turn1 = ContextUsage(
            usedTokens = 11_283L,
            contextWindowSize = 1_048_576L,
            usagePercent = 1.08,
            inputTokens = 11_250L,
            outputTokens = 33L,
            cachedReadTokens = 4_096L,
            cachedWriteTokens = 512L,
            thoughtTokens = 31L,
            totalTokens = 11_283L,
            updatedAt = "2026-12-02T01:45:00Z"
        )
        val turn2Breakdown = ContextUsage(
            inputTokens = 15_000L,
            outputTokens = 200L,
            cachedReadTokens = 0L,
            cachedWriteTokens = 0L,
            thoughtTokens = 0L,
            totalTokens = 15_200L,
            updatedAt = "2026-12-02T01:46:00Z"
        )

        val merged = turn1.mergeWith(turn2Breakdown)
        assertEquals(ContextUsage.EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS, merged.contextWindowSize)
        assertEquals(ContextUsage.EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS, merged.effectiveContextWindowSize)
        assertEquals(1_048_576L, merged.rawContextWindowSize)
        assertTrue(merged.isCappedFromLargerWindow)
        assertEquals(15_000L, merged.inputTokens)
        assertEquals(200L, merged.outputTokens)
        assertEquals(0L, merged.cachedReadTokens)
        assertEquals(0L, merged.cachedWriteTokens)
        assertEquals(0L, merged.thoughtTokens)
        assertEquals(15_200L, merged.totalTokens)
        assertEquals("2026-12-02T01:46:00Z", merged.updatedAt)

        // Pure usage_update (no breakdown data) must still preserve turn2's breakdown
        val pureWindowUpdate = ContextUsage(
            usedTokens = 15_200L,
            contextWindowSize = 1_048_576L,
            updatedAt = "2026-12-02T01:46:01Z"
        )
        val afterWindow = merged.mergeWith(pureWindowUpdate)
        assertEquals(15_200L, afterWindow.usedTokens)
        assertEquals(ContextUsage.EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS, afterWindow.effectiveContextWindowSize)
        assertEquals(1_048_576L, afterWindow.rawContextWindowSize)
        assertTrue(afterWindow.isCappedFromLargerWindow)
        assertEquals(15_000L, afterWindow.inputTokens)
        assertEquals(200L, afterWindow.outputTokens)
        assertEquals(0L, afterWindow.cachedReadTokens)
        assertEquals(0L, afterWindow.thoughtTokens)
    }

    @Test
    fun `caps 1M nominal context window to 512K effective limit while preserving smaller windows`() {
        // Legacy/unmodified 1M payload: 262,144 used out of 1,048,576 -> 50% of 512K (524,288)
        val rawOneMillion = ContextUsage(
            usedTokens = 262_144L,
            contextWindowSize = 1_048_576L,
            usagePercent = 25.0
        )
        assertEquals(524_288L, rawOneMillion.effectiveContextWindowSize)
        assertTrue(rawOneMillion.isCappedFromLargerWindow)
        assertEquals(50.0, rawOneMillion.computedPercent, 0.001)
        assertEquals(0.5f, rawOneMillion.fraction, 0.001f)
        assertEquals(262_144L, rawOneMillion.remainingTokens)

        // Bridge v0.3.3 already-normalized payload with raw_context_window_size preserved
        val bridgeNormalized = AgyJson.decodeFromString(
            ContextUsage.serializer(),
            """
            {
              "used_tokens": 292000,
              "context_window_size": 524288,
              "raw_context_window_size": 1048576,
              "usage_percent": 55.7
            }
            """.trimIndent()
        )
        assertEquals(524_288L, bridgeNormalized.effectiveContextWindowSize)
        assertEquals(1_048_576L, bridgeNormalized.rawContextWindowSize)
        assertTrue(bridgeNormalized.isCappedFromLargerWindow)
        assertEquals(55.7, bridgeNormalized.computedPercent, 0.05)
        assertEquals(524_288L - 292_000L, bridgeNormalized.remainingTokens)

        // Smaller window (< 512K) stays untouched and is NOT marked capped
        val smallerWindow = ContextUsage(
            usedTokens = 100_000L,
            contextWindowSize = 200_000L
        )
        assertEquals(200_000L, smallerWindow.effectiveContextWindowSize)
        assertFalse(smallerWindow.isCappedFromLargerWindow)
        assertEquals(50.0, smallerWindow.computedPercent, 0.001)
        assertEquals(100_000L, smallerWindow.remainingTokens)

        // Overflow past 512K clamps cleanly to 100% / 0 remaining
        val past512K = ContextUsage(
            usedTokens = 600_000L,
            contextWindowSize = 1_048_576L
        )
        assertEquals(100.0, past512K.computedPercent, 0.001)
        assertEquals(1.0f, past512K.fraction, 0.001f)
        assertEquals(0L, past512K.remainingTokens)
    }
}
