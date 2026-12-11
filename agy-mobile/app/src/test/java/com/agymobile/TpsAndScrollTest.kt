package com.agymobile

import com.agymobile.data.repository.IncrementalChatAccumulator
import com.agymobile.model.AgyJson
import com.agymobile.model.ChatItem
import com.agymobile.model.ContextUsage
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import com.agymobile.model.SessionMetrics
import com.agymobile.model.TurnMetrics
import com.agymobile.ui.screens.ScrollFollowSignal
import com.agymobile.ui.screens.StickyBottomScrollState
import com.agymobile.ui.screens.hasScrollableTailOverflow
import com.agymobile.ui.screens.shouldFollowTailOnSignal
import com.agymobile.ui.screens.shouldShowJumpToBottom
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TpsAndScrollTest {

    private fun jsonObj(raw: String): JsonObject =
        AgyJson.decodeFromString(JsonObject.serializer(), raw)

    @Test
    fun `generated token calculation distinguishes inclusive Gemini vs disjoint output and thought`() {
        // Gemini inclusive accounting: input (11250) includes cached_read (9200),
        // output (33) includes thought (31), total = 11283. Cached must NOT be double-counted.
        val geminiInclusive = TurnMetrics(
            inputTokens = 11_250L,
            outputTokens = 33L,
            thoughtTokens = 31L,
            cachedReadTokens = 9_200L,
            totalTokens = 11_283L
        )
        assertEquals(33L, geminiInclusive.generatedTokens)

        // Disjoint accounting (e.g. Anthropic / separate thought total):
        // input (2050) + cached_read (9200) + cached_write (1100) = 12350 promptTotal,
        // output (320) + thought (180) = 500, total = 12850.
        val disjoint = TurnMetrics(
            inputTokens = 2_050L,
            outputTokens = 320L,
            thoughtTokens = 180L,
            cachedReadTokens = 9_200L,
            cachedWriteTokens = 1_100L,
            totalTokens = 12_850L
        )
        assertEquals(500L, disjoint.generatedTokens)

        // Within tolerance (-4) still recognizes disjoint accounting
        val disjointNearBoundary = TurnMetrics(
            inputTokens = 5_000L,
            outputTokens = 300L,
            thoughtTokens = 200L,
            totalTokens = 5_496L
        )
        assertEquals(500L, disjointNearBoundary.generatedTokens)

        // fromUsageFallback also uses unified generated token accounting
        val fallbackDisjoint = TurnMetrics.fromUsageFallback(
            usage = ContextUsage(
                inputTokens = 2_050L,
                outputTokens = 320L,
                thoughtTokens = 180L,
                cachedReadTokens = 9_200L,
                cachedWriteTokens = 1_100L,
                totalTokens = 12_850L
            ),
            durationMs = 6_000L,
            ttftMs = 1_000L
        )
        assertEquals(500L, fallbackDisjoint.generatedTokens)
        assertEquals(100.0, fallbackDisjoint.generationTps, 0.01)
    }

    @Test
    fun `primary effectiveTps never falls back to full-turn overall tps when generationTps is zero or generationMs under 150`() {
        val zeroGenTps = TurnMetrics(
            durationMs = 10_000L,
            ttftMs = 1_500L,
            generationMs = 0L,
            inputTokens = 2_000L,
            outputTokens = 60L,
            cachedReadTokens = 1_600L,
            totalTokens = 2_060L,
            tps = 6.0,
            generationTps = 0.0,
            cacheHitPercent = 80.0,
            cacheSavedTokens = 1_600L
        )
        assertEquals(0.0, zeroGenTps.effectiveTps, 0.0001)
        val summaryWithoutTps = zeroGenTps.formatCompactSummary()
        assertFalse(summaryWithoutTps.contains("tok/s"))
        assertTrue(summaryWithoutTps.contains("80.0%"))
        assertTrue(summaryWithoutTps.contains("10.0s"))

        val subThresholdBurst = zeroGenTps.copy(
            generationMs = 149L,
            generationTps = 402.68
        )
        assertEquals(0.0, subThresholdBurst.effectiveTps, 0.0001)
        assertFalse(subThresholdBurst.formatCompactSummary().contains("tok/s"))

        val validBurst = zeroGenTps.copy(
            generationMs = 150L,
            generationTps = 400.0
        )
        assertEquals(400.0, validBurst.effectiveTps, 0.01)
        assertTrue(validBurst.formatCompactSummary().contains("400.0 tok/s"))

        // fromUsageFallback omits generationTps when generationMs < 150ms
        val shortFallback = TurnMetrics.fromUsageFallback(
            usage = ContextUsage(inputTokens = 1_000L, outputTokens = 25L, totalTokens = 1_025L),
            durationMs = 500L,
            ttftMs = 400L
        )
        assertEquals(0L, shortFallback.generationMs)
        assertEquals(0.0, shortFallback.generationTps, 0.0001)
        assertEquals(0.0, shortFallback.effectiveTps, 0.0001)

        // SessionMetrics effectiveLastTps / effectiveAvgTps also refuse misleading overall fallback
        val sessionMetrics = SessionMetrics(
            turnCount = 1,
            lastTps = 6.0,
            lastGenerationTps = 0.0,
            avgTps = 6.0,
            avgGenerationTps = 0.0
        )
        assertEquals(0.0, sessionMetrics.effectiveLastTps, 0.0001)
        assertEquals(0.0, sessionMetrics.effectiveAvgTps, 0.0001)
    }

    @Test
    fun `live token estimator weights CJK Hiragana Katakana Hangul at 0_65 and excludes emojis and symbols`() {
        // 10 CJK + 10 Kana + 10 Hangul = 30 * 0.65 = 19.5 -> 19 tokens
        val cjkAndKanaAndHangul = "中文测试汉字总共十个あいうえおカキクケコ가나다라마바사아자차"
        assertEquals(30, cjkAndKanaAndHangul.length)
        assertEquals(19L, TurnMetrics.estimateTokensFromText(cjkAndKanaAndHangul))

        // 20 emojis (40 UTF-16 code units, all >= 0x2E80 via surrogate pairs) must use 0.25 weight, NOT 0.65!
        val emojis = "🚀".repeat(20)
        assertEquals(10L, TurnMetrics.estimateTokensFromText(emojis))

        // 20 box-drawing / arrows / symbols (0x2190..0x27BF, < 0x3040): 20 * 0.25 = 5 tokens
        val symbols = "→★✓─═".repeat(4)
        assertEquals(5L, TurnMetrics.estimateTokensFromText(symbols))

        // 20 ASCII chars: 20 * 0.25 = 5 tokens
        assertEquals(5L, TurnMetrics.estimateTokensFromText("abcdefghij1234567890"))
    }

    @Test
    fun `active stream duration excludes idle gaps over 2000ms and hides live tps below 150ms`() {
        val acc = IncrementalChatAccumulator()
        acc.appendAll(
            listOf(
                EventEnvelope(
                    seq = 1L,
                    ts = "2026-12-11T04:00:00.000Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":"第一段正在流式输出内容"}""")
                ),
                // +100ms (still < 150ms -> live ~tok/s must remain hidden)
                EventEnvelope(
                    seq = 2L,
                    ts = "2026-12-11T04:00:00.100Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":"继续输出更多中文文本"}""")
                )
            )
        )
        val underThreshold = acc.snapshot().items.single() as ChatItem.AgentMessage
        assertEquals(100L, underThreshold.activeStreamMs)
        assertEquals(0.0, TurnMetrics.computeLiveTps(underThreshold.text, underThreshold.activeStreamMs), 0.0001)

        // +300ms (total active = 400ms >= 150ms), then a 5000ms idle pause (>2000ms, ignored!),
        // then +200ms active burst (total active = 600ms).
        acc.appendAll(
            listOf(
                EventEnvelope(
                    seq = 3L,
                    ts = "2026-12-11T04:00:00.400Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":"第三段解码完成"}""")
                ),
                EventEnvelope(
                    seq = 4L,
                    ts = "2026-12-11T04:00:05.400Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":"长停顿后继续"}""")
                ),
                EventEnvelope(
                    seq = 5L,
                    ts = "2026-12-11T04:00:05.600Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":"收尾输出。"}""")
                )
            )
        )

        val streamingMsg = acc.snapshot().items.single() as ChatItem.AgentMessage
        assertEquals(600L, streamingMsg.activeStreamMs)
        val expectedTokens = TurnMetrics.estimateTokensFromText(streamingMsg.text)
        val expectedTps = TurnMetrics.computeTps(expectedTokens, 600L)
        assertEquals(expectedTps, TurnMetrics.computeLiveTps(streamingMsg.text, streamingMsg.activeStreamMs), 0.01)
    }

    @Test
    fun `hasScrollableTailOverflow detects overflowing single-turn replies and suppresses minor spacer jitter`() {
        val trailingSpacerPx = 66
        val thresholdPx = 72
        val viewportEnd = 2000
        val afterPadding = 42
        val contentEnd = viewportEnd - afterPadding // 1958

        // Empty or already at bottom -> false
        assertFalse(
            hasScrollableTailOverflow(
                canScrollForward = false,
                totalItemsCount = 2,
                lastVisibleIndex = 1,
                lastVisibleBottomPx = contentEnd,
                viewportEndOffsetPx = viewportEnd,
                afterContentPaddingPx = afterPadding,
                trailingSpacerPx = trailingSpacerPx,
                thresholdPx = thresholdPx
            )
        )

        // Single-turn conversation (totalItemsCount = 3: user + streaming agent + bottom_spacer)
        // where streaming reply grows 120px past contentEnd -> FAB must appear even when entries.size <= 2!
        assertTrue(
            hasScrollableTailOverflow(
                canScrollForward = true,
                totalItemsCount = 3,
                lastVisibleIndex = 1, // last real entry (total - 2)
                lastVisibleBottomPx = contentEnd + 120,
                viewportEndOffsetPx = viewportEnd,
                afterContentPaddingPx = afterPadding,
                trailingSpacerPx = trailingSpacerPx,
                thresholdPx = thresholdPx
            )
        )

        // Only bottom_spacer overhanging by 20px (< 72px threshold) -> suppressed to avoid FAB flicker
        assertFalse(
            hasScrollableTailOverflow(
                canScrollForward = true,
                totalItemsCount = 3,
                lastVisibleIndex = 2, // bottom_spacer (total - 1)
                lastVisibleBottomPx = contentEnd + 20,
                viewportEndOffsetPx = viewportEnd,
                afterContentPaddingPx = afterPadding,
                trailingSpacerPx = trailingSpacerPx,
                thresholdPx = thresholdPx
            )
        )

        // Scrolled far up with offscreen items below -> true
        assertTrue(
            hasScrollableTailOverflow(
                canScrollForward = true,
                totalItemsCount = 8,
                lastVisibleIndex = 3,
                lastVisibleBottomPx = contentEnd,
                viewportEndOffsetPx = viewportEnd,
                afterContentPaddingPx = afterPadding,
                trailingSpacerPx = trailingSpacerPx,
                thresholdPx = thresholdPx
            )
        )
    }

    @Test
    fun `sticky bottom state stays pinned on new messages, tail height growth, and tall single-frame bursts`() {
        val viewportEnd = 2000
        val afterPadding = 42
        val contentEnd = viewportEnd - afterPadding // 1958

        var state = StickyBottomScrollState()
        assertTrue(state.isPinnedToBottom)

        // Short list fitting completely inside viewport stays pinned without forcing a redundant scroll.
        assertFalse(
            shouldFollowTailOnSignal(
                ScrollFollowSignal(
                    isPinned = state.isPinnedToBottom,
                    hasCompletedInitial = state.hasCompletedInitialScroll,
                    entriesCount = 2,
                    totalItemsCount = 3,
                    lastVisibleIndex = 2,
                    lastVisibleBottomPx = 900,
                    viewportEndOffsetPx = viewportEnd,
                    afterContentPaddingPx = afterPadding,
                    canScrollForward = false,
                    isUserScrollInProgress = false
                )
            )
        )
        state = state.onInitialScrollSettled()
        assertTrue(state.isPinnedToBottom)

        // Incremental streaming growth on the tail pushes bottom_spacer past contentEnd -> follow immediately.
        assertTrue(
            shouldFollowTailOnSignal(
                ScrollFollowSignal(
                    isPinned = state.isPinnedToBottom,
                    hasCompletedInitial = state.hasCompletedInitialScroll,
                    entriesCount = 2,
                    totalItemsCount = 3,
                    lastVisibleIndex = 2,
                    lastVisibleBottomPx = contentEnd + 48,
                    viewportEndOffsetPx = viewportEnd,
                    afterContentPaddingPx = afterPadding,
                    canScrollForward = true,
                    isUserScrollInProgress = false
                )
            )
        )

        // Tall single-frame burst pushing bottom_spacer completely offscreen must NOT unpin when user did not scroll up.
        state = state.onScrollPositionSample(
            hasOverflow = true,
            isScrollInProgress = false,
            canScrollBackward = true
        )
        assertTrue(state.isPinnedToBottom)
        assertFalse(shouldShowJumpToBottom(state, hasOverflow = true))
        assertTrue(
            shouldFollowTailOnSignal(
                ScrollFollowSignal(
                    isPinned = state.isPinnedToBottom,
                    hasCompletedInitial = state.hasCompletedInitialScroll,
                    entriesCount = 3,
                    totalItemsCount = 4,
                    lastVisibleIndex = 2, // bottom_spacer pushed offscreen by large chunk/new item
                    lastVisibleBottomPx = contentEnd + 1200,
                    viewportEndOffsetPx = viewportEnd,
                    afterContentPaddingPx = afterPadding,
                    canScrollForward = true,
                    isUserScrollInProgress = false
                )
            )
        )
    }

    @Test
    fun `sticky bottom state unpins immediately on upward user drag, ignores streaming while unpinned, and re-pins at bottom or jump`() {
        var state = StickyBottomScrollState().onInitialScrollSettled()

        // First pixel of upward drag (still inside bottom threshold where hasOverflow is momentarily false)
        // must immediately unpin and stay unpinned while the upward drag is active.
        state = state.onUserScrollAway()
        assertFalse(state.isPinnedToBottom)
        state = state.onScrollPositionSample(
            hasOverflow = false,
            isScrollInProgress = true,
            canScrollBackward = true
        )
        assertFalse(state.isPinnedToBottom)

        // User stops scrolling further up above the threshold -> remains unpinned and exposes jump button.
        state = state.onScrollPositionSample(
            hasOverflow = true,
            isScrollInProgress = false,
            canScrollBackward = true
        )
        assertFalse(state.isPinnedToBottom)
        assertTrue(shouldShowJumpToBottom(state, hasOverflow = true))

        // Incoming items or streaming height growth while unpinned must NOT trigger auto-scroll.
        assertFalse(
            shouldFollowTailOnSignal(
                ScrollFollowSignal(
                    isPinned = state.isPinnedToBottom,
                    hasCompletedInitial = state.hasCompletedInitialScroll,
                    entriesCount = 10,
                    totalItemsCount = 11,
                    lastVisibleIndex = 6,
                    lastVisibleBottomPx = 1958,
                    viewportEndOffsetPx = 2000,
                    afterContentPaddingPx = 42,
                    canScrollForward = true,
                    isUserScrollInProgress = false
                )
            )
        )

        // Manually scrolling back down within bottom tolerance re-pins immediately.
        state = state.onUserScrollTowardBottom()
        state = state.onScrollPositionSample(
            hasOverflow = false,
            isScrollInProgress = true,
            canScrollBackward = true
        )
        assertTrue(state.isPinnedToBottom)
        assertFalse(shouldShowJumpToBottom(state, hasOverflow = false))

        // Active drag still suppresses programmatic scroll on the exact frame the finger is down.
        assertFalse(
            shouldFollowTailOnSignal(
                ScrollFollowSignal(
                    isPinned = true,
                    hasCompletedInitial = true,
                    entriesCount = 10,
                    totalItemsCount = 11,
                    lastVisibleIndex = 10,
                    lastVisibleBottomPx = 1990,
                    viewportEndOffsetPx = 2000,
                    afterContentPaddingPx = 42,
                    canScrollForward = true,
                    isUserScrollInProgress = true
                )
            )
        )

        // Explicit jump-to-bottom and send-prompt both re-pin.
        state = state.onUserScrollAway().onJumpToBottom()
        assertTrue(state.isPinnedToBottom)

        state = state.onUserScrollAway().onUserSendPrompt()
        assertTrue(state.isPinnedToBottom)

        // Collapsing content so nothing remains above or below also re-pins cleanly.
        state = state.onUserScrollAway().onScrollPositionSample(
            hasOverflow = false,
            isScrollInProgress = true,
            canScrollBackward = false
        )
        assertTrue(state.isPinnedToBottom)
    }
}
