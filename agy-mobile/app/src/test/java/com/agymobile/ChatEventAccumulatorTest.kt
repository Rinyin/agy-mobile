package com.agymobile

import com.agymobile.data.repository.ChatEventAccumulator
import com.agymobile.data.repository.IncrementalChatAccumulator
import com.agymobile.data.repository.OptimisticUserMessage
import com.agymobile.model.AgyJson
import com.agymobile.model.AttachmentSummary
import com.agymobile.model.ChatItem
import com.agymobile.model.EventEnvelope
import com.agymobile.model.EventType
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test
    fun `parses bridge string turn_started with attachments and merges user_message_chunk history replay`() {
        val events = listOf(
            // Historical CLI session replay via ACP user_message_chunk
            EventEnvelope(
                seq = 1,
                ts = "2026-12-02T02:00:00Z",
                sessionId = "s_cli",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"user_message_chunk","text":"你好，请帮我"}""")
            ),
            EventEnvelope(
                seq = 2,
                ts = "2026-12-02T02:00:00Z",
                sessionId = "s_cli",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"user_message_chunk","text":"检查一下日志。"}""")
            ),
            EventEnvelope(
                seq = 3,
                ts = "2026-12-02T02:00:01Z",
                sessionId = "s_cli",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"message_chunk","text":"好的，正在查看。"}""")
            ),
            // Live mobile prompt turn.started with string user_message (exact agy-bridge server.go format)
            EventEnvelope(
                seq = 4,
                ts = "2026-12-02T02:01:00Z",
                sessionId = "s_cli",
                type = EventType.TURN_STARTED,
                payload = jsonObj(
                    """
                    {
                      "turn_id": "turn_ab12",
                      "user_message": "再看看截图",
                      "attachments": [
                        {"attachment_id": "att_9", "kind": "image", "filename": "err.png", "mime_type": "image/png", "size": 1024}
                      ]
                    }
                    """.trimIndent()
                )
            ),
            // Echoed user_message_chunk right after turn.started must NOT create a duplicate bubble
            EventEnvelope(
                seq = 5,
                ts = "2026-12-02T02:01:00Z",
                sessionId = "s_cli",
                type = EventType.SESSION_UPDATE,
                payload = jsonObj("""{"kind":"user_message_chunk","text":"再看看截图"}""")
            )
        )

        val result = ChatEventAccumulator.accumulate(events)
        assertEquals(3, result.items.size)

        val historicalUser = result.items[0] as ChatItem.UserMessage
        assertEquals("你好，请帮我检查一下日志。", historicalUser.text)

        val historicalAgent = result.items[1] as ChatItem.AgentMessage
        assertEquals("好的，正在查看。", historicalAgent.text)
        assertFalse(historicalAgent.isStreaming)

        val mobileUser = result.items[2] as ChatItem.UserMessage
        assertEquals("turn_ab12", mobileUser.turnId)
        assertEquals("再看看截图", mobileUser.text)
        assertEquals(1, mobileUser.attachments.size)
        assertEquals("att_9", mobileUser.attachments[0].attachmentId)
    }

    @Test
    fun `optimistic user message shows immediately and deduplicates cleanly when turn_started arrives`() {
        val acc = IncrementalChatAccumulator()
        val opt = OptimisticUserMessage(
            localId = "local_1",
            turnId = "turn_99",
            text = "运行测试",
            attachments = listOf(AttachmentSummary(attachmentId = "a1", filename = "log.txt")),
            baselineMaxSeq = 0L,
            timestamp = "2026-12-02T02:05:00Z"
        )

        // Before server confirms: optimistic bubble is visible
        val before = acc.snapshot(listOf(opt))
        assertEquals(1, before.items.size)
        val pendingMsg = before.items[0] as ChatItem.UserMessage
        assertEquals("运行测试", pendingMsg.text)
        assertEquals("opt_local_1", pendingMsg.id)

        // When server turn.started arrives: optimistic bubble deduplicates seamlessly
        acc.append(
            EventEnvelope(
                seq = 10,
                ts = "2026-12-02T02:05:01Z",
                sessionId = "s1",
                type = EventType.TURN_STARTED,
                payload = jsonObj("""{"turn_id":"turn_99","user_message":"运行测试"}""")
            )
        )
        val after = acc.snapshot(listOf(opt))
        assertEquals(1, after.items.size)
        val confirmedMsg = after.items[0] as ChatItem.UserMessage
        assertEquals("user_turn_99", confirmedMsg.id)
        assertEquals("运行测试", confirmedMsg.text)
        assertTrue(acc.isConfirmedByServer(opt))
    }

    @Test
    fun `incremental accumulator extracts agent_activity_update and matches batch output on out-of-order replay`() {
        val acc = IncrementalChatAccumulator()
        assertTrue(
            acc.append(
                EventEnvelope(
                    seq = 30,
                    ts = "2026-12-02T02:10:02Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":" world"}""")
                )
            )
        )
        // Out-of-order earlier chunk arrives
        assertTrue(
            acc.append(
                EventEnvelope(
                    seq = 29,
                    ts = "2026-12-02T02:10:01Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":"hello"}""")
                )
            )
        )
        // Duplicate seq ignored
        assertFalse(
            acc.append(
                EventEnvelope(
                    seq = 29,
                    ts = "2026-12-02T02:10:01Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj("""{"kind":"message_chunk","text":"hello"}""")
                )
            )
        )
        assertTrue(
            acc.append(
                EventEnvelope(
                    seq = 31,
                    ts = "2026-12-02T02:10:03Z",
                    sessionId = "s1",
                    type = EventType.SESSION_UPDATE,
                    payload = jsonObj(
                        """
                        {
                          "kind": "agent_activity_update",
                          "activity": {
                            "subagents": [
                              {"id": "sub_1", "role": "researcher", "status": "running", "prompt": "Check logs"}
                            ],
                            "swarm": {
                              "active": true,
                              "title": "AgyMobile v0.3",
                              "members": [{"name": "android-core", "state": "working", "last_post_seq": 100}],
                              "messages": [{"seq": 100, "agent": "android-core", "text": "Contract ready", "kind": "post"}],
                              "board_head": 100
                            }
                          }
                        }
                        """.trimIndent()
                    )
                )
            )
        )

        val snap = acc.snapshot()
        assertEquals(1, snap.items.size)
        assertEquals("hello world", (snap.items[0] as ChatItem.AgentMessage).text)
        assertNotNull(snap.latestAgentActivity)
        assertEquals(1, snap.latestAgentActivity!!.runningSubagentCount)
        assertTrue(snap.latestAgentActivity!!.hasSwarm)
        assertEquals("AgyMobile v0.3", snap.latestAgentActivity!!.swarm!!.title)
    }
}
