package com.agymobile

import com.agymobile.data.repository.ChatEventAccumulator
import com.agymobile.model.AgyJson
import com.agymobile.model.ChatItem
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatEventAccumulatorTest {

    private fun jsonObj(raw: String): JsonObject =
        AgyJson.decodeFromString(JsonObject.serializer(), raw)

    @Test
    fun `merges streaming thought and message chunks, updates tool call and plan, and deduplicates seq`() {
        val events = listOf(
            // Deliberately out of order & duplicate seq=12
            EventEnvelope(
                seq = 12,
                ts = "2026-12-01T15:00:02Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"thought_chunk","text":"step 2."}""")
            ),
            EventEnvelope(
                seq = 10,
                ts = "2026-12-01T15:00:00Z",
                sessionId = "s1",
                type = EventType.TURN_STARTED,
                payload = jsonObj("""{"turn_id":"t1","user_message":{"text":"Refactor auth"}}""")
            ),
            EventEnvelope(
                seq = 11,
                ts = "2026-12-01T15:00:01Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"thought_chunk","text":"Thinking: "}""")
            ),
            EventEnvelope(
                seq = 12,
                ts = "2026-12-01T15:00:02Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"thought_chunk","text":"step 2."}""")
            ),
            EventEnvelope(
                seq = 13,
                ts = "2026-12-01T15:00:03Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj(
                    """
                    {
                      "kind": "plan",
                      "steps": [
                        {"id": "1", "title": "Inspect code", "status": "in_progress"},
                        {"id": "2", "title": "Write tests", "status": "pending"}
                      ]
                    }
                    """.trimIndent()
                )
            ),
            EventEnvelope(
                seq = 14,
                ts = "2026-12-01T15:00:04Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj(
                    """{"kind":"tool_call","tool_call_id":"tc_1","tool_name":"read_file","status":"running","input_summary":"auth.go"}"""
                )
            ),
            EventEnvelope(
                seq = 15,
                ts = "2026-12-01T15:00:05Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj(
                    """{"kind":"tool_call_update","tool_call_id":"tc_1","status":"completed","output":"package auth"}"""
                )
            ),
            EventEnvelope(
                seq = 16,
                ts = "2026-12-01T15:00:06Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"message_chunk","text":"Done: "}""")
            ),
            // Raw ACP agent_message_chunk nested content format
            EventEnvelope(
                seq = 17,
                ts = "2026-12-01T15:00:07Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"refactored!"}}""")
            ),
            EventEnvelope(
                seq = 18,
                ts = "2026-12-01T15:00:08Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"sessionUpdate":"session_info_update","title":"Auth Refactor"}""")
            ),
            EventEnvelope(
                seq = 19,
                ts = "2026-12-01T15:00:09Z",
                sessionId = "s1",
                type = EventType.TURN_COMPLETED,
                payload = jsonObj("""{"turn_id":"t1","stop_reason":"end_turn"}""")
            )
        )

        val result = ChatEventAccumulator.accumulate(events)
        assertEquals("Auth Refactor", result.latestTitle)
        assertEquals(5, result.items.size)

        val user = result.items[0] as ChatItem.UserMessage
        assertEquals("Refactor auth", user.text)

        val thought = result.items[1] as ChatItem.ThoughtBlock
        assertEquals("Thinking: step 2.", thought.text)
        assertFalse(thought.isStreaming)

        val plan = result.items[2] as ChatItem.PlanCard
        assertEquals(2, plan.steps.size)
        assertEquals("Inspect code", plan.steps[0].title)

        val tool = result.items[3] as ChatItem.ToolCallCard
        assertEquals("read_file", tool.toolName)
        assertEquals("completed", tool.status)
        assertEquals("auth.go", tool.inputSummary)
        assertEquals("package auth", tool.output)

        val agent = result.items[4] as ChatItem.AgentMessage
        assertEquals("Done: refactored!", agent.text)
        assertFalse(agent.isStreaming)
    }

    @Test
    fun `extracts config_update and renders turn failed error notice`() {
        val events = listOf(
            EventEnvelope(
                seq = 1,
                ts = "2026-12-01T15:00:00Z",
                sessionId = "s1",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj(
                    """
                    {
                      "kind": "config_update",
                      "configOptions": [
                        {
                          "id": "thought_level",
                          "name": "Thinking Level",
                          "category": "thought_level",
                          "currentValue": "xhigh",
                          "options": [{"value": "high", "name": "High"}, {"value": "xhigh", "name": "Extra"}]
                        }
                      ],
                      "currentModeId": "plan"
                    }
                    """.trimIndent()
                )
            ),
            EventEnvelope(
                seq = 2,
                ts = "2026-12-01T15:00:01Z",
                sessionId = "s1",
                type = EventType.TURN_FAILED,
                payload = jsonObj("""{"error_code":"AGY_AUTH_REQUIRED","message":"Authentication required"}""")
            )
        )

        val result = ChatEventAccumulator.accumulate(events)
        assertEquals("xhigh", result.latestConfig?.thinkingOption?.currentValue)
        assertEquals("plan", result.latestConfig?.resolvedCurrentModeId)
        assertEquals(1, result.items.size)
        val err = result.items[0] as ChatItem.ErrorNotice
        assertEquals("AGY_AUTH_REQUIRED", err.errorCode)
        assertTrue(err.message.contains("Authentication"))
    }
}
