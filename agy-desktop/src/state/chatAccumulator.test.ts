import { describe, expect, it } from 'vitest';
import {
  accumulateChatEvents,
  buildChatTimelineEntries,
  formatOperationSummary,
  IncrementalChatAccumulator,
} from './chatAccumulator';
import type { EventEnvelope } from '../types/models';

describe('IncrementalChatAccumulator & Operation Grouping', () => {
  it('merges consecutive streaming chunks and settles on turn.completed', () => {
    const acc = new IncrementalChatAccumulator();
    acc.append({
      seq: 1,
      ts: '2026-12-01T10:00:00Z',
      session_id: 's1',
      type: 'turn.started',
      payload: { turn_id: 't1', user_message: 'Hello world' },
    });
    acc.append({
      seq: 2,
      ts: '2026-12-01T10:00:01Z',
      session_id: 's1',
      type: 'session.update',
      payload: { kind: 'thought_chunk', text: 'Plan ' },
    });
    acc.append({
      seq: 3,
      ts: '2026-12-01T10:00:02Z',
      session_id: 's1',
      type: 'session.update',
      payload: { kind: 'thought_chunk', text: 'step 1' },
    });
    acc.append({
      seq: 4,
      ts: '2026-12-01T10:00:03Z',
      session_id: 's1',
      type: 'session.update',
      payload: { kind: 'message_chunk', text: 'Hi ' },
    });
    acc.append({
      seq: 5,
      ts: '2026-12-01T10:00:04Z',
      session_id: 's1',
      type: 'session.update',
      payload: { kind: 'message_chunk', text: 'there!' },
    });

    const live = acc.snapshot([], false);
    expect(live.items).toHaveLength(3);
    expect(live.items[1]).toMatchObject({
      kind: 'thought_block',
      text: 'Plan step 1',
      isStreaming: false,
    });
    expect(live.items[2]).toMatchObject({
      kind: 'agent_message',
      text: 'Hi there!',
      isStreaming: true,
    });

    acc.append({
      seq: 6,
      ts: '2026-12-01T10:00:05Z',
      session_id: 's1',
      type: 'turn.completed',
      payload: { turn_id: 't1', stop_reason: 'end_turn' },
    });

    const settled = acc.snapshot([], false);
    expect(settled.items[2]).toMatchObject({ kind: 'agent_message', isStreaming: false });
  });

  it('deduplicates duplicate seq and re-sorts out-of-order replay frames', () => {
    const acc = new IncrementalChatAccumulator();
    expect(
      acc.append({
        seq: 10,
        ts: '2026-12-01T10:00:10Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'World' },
      })
    ).toBe(true);
    // Duplicate ignored
    expect(
      acc.append({
        seq: 10,
        ts: '2026-12-01T10:00:10Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'World' },
      })
    ).toBe(false);
    // Out-of-order earlier frame triggers deterministic rebuild
    expect(
      acc.append({
        seq: 5,
        ts: '2026-12-01T10:00:05Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'Hello ' },
      })
    ).toBe(true);

    const snap = acc.snapshot();
    expect(snap.items).toHaveLength(1);
    expect(snap.items[0]).toMatchObject({ kind: 'agent_message', text: 'Hello World' });
  });

  it('folds consecutive thought + tool calls + plan into OperationGroup', () => {
    const events: EventEnvelope[] = [
      {
        seq: 1,
        ts: 't',
        session_id: 's1',
        type: 'turn.started',
        payload: { turn_id: 't1', user_message: 'Inspect proxy' },
      },
      {
        seq: 2,
        ts: 't',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'thought_chunk', text: 'Checking files...' },
      },
      {
        seq: 3,
        ts: 't',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'tool_call', tool_call_id: 'tc1', tool_name: 'read_file', title: 'Read go.mod' },
      },
      {
        seq: 4,
        ts: 't',
        session_id: 's1',
        type: 'session.update',
        payload: {
          kind: 'tool_call_update',
          tool_call_id: 'tc1',
          output: 'module agy-bridge',
        },
      },
      {
        seq: 5,
        ts: 't',
        session_id: 's1',
        type: 'session.update',
        payload: {
          kind: 'tool_call',
          tool_call_id: 'tc2',
          tool_name: 'run_command',
          title: 'go test',
          status: 'completed',
        },
      },
      {
        seq: 6,
        ts: 't',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'Done!' },
      },
      {
        seq: 7,
        ts: 't',
        session_id: 's1',
        type: 'turn.completed',
        payload: { stop_reason: 'end_turn' },
      },
    ];

    const timeline = accumulateChatEvents(events, null, [], true);
    const entries = buildChatTimelineEntries(timeline.items, false);
    expect(entries).toHaveLength(3);
    expect(entries[0].type).toBe('single');
    expect(entries[1].type).toBe('operation_group');
    if (entries[1].type === 'operation_group') {
      expect(entries[1].items).toHaveLength(3);
      expect(entries[1].isActive).toBe(false);
      expect(formatOperationSummary(entries[1].items, false, false)).toContain('3 steps');
      expect(formatOperationSummary(entries[1].items, false, false)).toContain('2 tool calls');
    }
    expect(entries[2].type).toBe('single');
  });

  it('normalizes 1M context window to 512K effective cap and parses available_commands', () => {
    const timeline = accumulateChatEvents([
      {
        seq: 1,
        ts: '2026-12-01T10:00:00Z',
        session_id: 's1',
        type: 'session.update',
        payload: {
          kind: 'usage_update',
          used_tokens: 262_144,
          context_window_size: 1_048_576,
        },
      },
      {
        seq: 2,
        ts: '2026-12-01T10:00:01Z',
        session_id: 's1',
        type: 'session.update',
        payload: {
          kind: 'available_commands',
          commands: [
            { name: '/compact', description: 'Compact history' },
            { name: 'review', description: 'Code review' },
          ],
        },
      },
    ]);

    expect(timeline.latestContextUsage?.context_window_size).toBe(524_288);
    expect(timeline.latestContextUsage?.raw_context_window_size).toBe(1_048_576);
    expect(timeline.latestContextUsage?.usage_percent).toBe(50);
    expect(timeline.latestCommands).toHaveLength(2);
    expect(timeline.latestCommands?.[0].name).toBe('compact');
  });

  it('attaches turn_metrics to final agent_message and captures session_metrics on turn.completed', () => {
    const timeline = accumulateChatEvents([
      {
        seq: 1,
        ts: '2026-12-01T10:00:00.000Z',
        session_id: 's1',
        type: 'turn.started',
        payload: { turn_id: 't1', user_message: 'Measure TPS' },
      },
      {
        seq: 2,
        ts: '2026-12-01T10:00:00.420Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'agent_message_chunk', text: 'Here is the result.' },
      },
      {
        seq: 3,
        ts: '2026-12-01T10:00:02.450Z',
        session_id: 's1',
        type: 'turn.completed',
        payload: {
          turn_id: 't1',
          stop_reason: 'end_turn',
          turn_metrics: {
            duration_ms: 2450,
            ttft_ms: 420,
            generation_ms: 2030,
            input_tokens: 11250,
            output_tokens: 320,
            thought_tokens: 90,
            cached_read_tokens: 9200,
            cached_write_tokens: 1100,
            uncached_input_tokens: 2050,
            total_tokens: 11570,
            tps: 130.61,
            generation_tps: 157.64,
            cache_hit_percent: 81.8,
            cache_saved_tokens: 9200,
          },
          session_metrics: {
            turn_count: 2,
            total_input_tokens: 22500,
            total_output_tokens: 640,
            total_thought_tokens: 180,
            total_cached_read_tokens: 18400,
            total_cached_write_tokens: 2200,
            total_uncached_input_tokens: 4100,
            total_tokens: 23140,
            total_duration_ms: 4900,
            total_generation_ms: 4060,
            last_tps: 130.61,
            last_generation_tps: 157.64,
            avg_tps: 130.61,
            avg_generation_tps: 157.64,
            last_ttft_ms: 420,
            last_cache_hit_percent: 81.8,
            cache_hit_percent: 81.8,
          },
        },
      },
    ]);

    const agentMsg = timeline.items.find((i) => i.kind === 'agent_message');
    expect(agentMsg?.kind).toBe('agent_message');
    if (agentMsg?.kind === 'agent_message') {
      expect(agentMsg.streamStartedAtMs).toBe(Date.parse('2026-12-01T10:00:00.420Z'));
      expect(agentMsg.turnMetrics?.generation_tps).toBe(157.64);
      expect(agentMsg.turnMetrics?.cache_hit_percent).toBe(81.8);
    }
    expect(timeline.latestSessionMetrics?.turn_count).toBe(2);
    expect(timeline.latestSessionMetrics?.avg_generation_tps).toBe(157.64);
  });

  it('fallback-computes turnMetrics & latestSessionMetrics from usage using capped active burst deltas (excluding tool waits & >2s gaps)', () => {
    const timeline = accumulateChatEvents([
      {
        seq: 1,
        ts: '2026-12-01T10:00:00.000Z',
        session_id: 's1',
        type: 'turn.started',
        payload: { turn_id: 't1', user_message: 'Legacy bridge test' },
      },
      {
        seq: 2,
        ts: '2026-12-01T10:00:00.500Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'Part 1 ' },
      },
      {
        seq: 3,
        ts: '2026-12-01T10:00:01.500Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'Part 2' },
      },
      {
        seq: 4,
        ts: '2026-12-01T10:00:02.000Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'tool_call', tool_call_id: 'tc_wait', tool_name: 'run_command', title: 'Run test' },
      },
      {
        seq: 5,
        ts: '2026-12-01T10:00:10.000Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'tool_call_update', tool_call_id: 'tc_wait', status: 'completed', output: 'ok' },
      },
      {
        seq: 6,
        ts: '2026-12-01T10:00:11.000Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'Final ' },
      },
      {
        seq: 7,
        ts: '2026-12-01T10:00:12.000Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'response' },
      },
      {
        seq: 8,
        ts: '2026-12-01T10:00:12.500Z',
        session_id: 's1',
        type: 'turn.completed',
        payload: {
          turn_id: 't1',
          stop_reason: 'end_turn',
          usage: {
            input_tokens: 10000,
            output_tokens: 200,
            cached_read_tokens: 8000,
            total_tokens: 10200,
          },
        },
      },
    ]);

    const agentMsgs = timeline.items.filter((i) => i.kind === 'agent_message');
    const finalMsg = agentMsgs[agentMsgs.length - 1];
    expect(finalMsg?.kind).toBe('agent_message');
    if (finalMsg?.kind === 'agent_message') {
      expect(finalMsg.turnMetrics?.duration_ms).toBe(12500);
      expect(finalMsg.turnMetrics?.ttft_ms).toBe(500);
      // Active bursts: 1000ms (seq 2->3) + 1000ms (seq 6->7) = 2000ms (tool wait excluded!)
      expect(finalMsg.turnMetrics?.generation_ms).toBe(2000);
      expect(finalMsg.turnMetrics?.generation_tps).toBe(100);
      expect(finalMsg.turnMetrics?.cache_hit_percent).toBe(80);
    }
    expect(timeline.latestSessionMetrics?.turn_count).toBe(1);
    expect(timeline.latestSessionMetrics?.cache_hit_percent).toBe(80);

    // Single-chunk legacy replay does NOT fabricate generation_tps from completedTs - firstChunkTs
    const singleChunk = accumulateChatEvents([
      {
        seq: 1,
        ts: '2026-12-01T10:00:00.000Z',
        session_id: 's2',
        type: 'turn.started',
        payload: { turn_id: 't2', user_message: 'One chunk' },
      },
      {
        seq: 2,
        ts: '2026-12-01T10:00:00.500Z',
        session_id: 's2',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'Short reply' },
      },
      {
        seq: 3,
        ts: '2026-12-01T10:00:10.500Z',
        session_id: 's2',
        type: 'turn.completed',
        payload: {
          turn_id: 't2',
          stop_reason: 'end_turn',
          usage: { input_tokens: 1000, output_tokens: 50, total_tokens: 1050 },
        },
      },
    ]);
    const singleMsg = singleChunk.items.find((i) => i.kind === 'agent_message');
    if (singleMsg?.kind === 'agent_message') {
      expect(singleMsg.turnMetrics?.generation_ms).toBe(0);
      expect(singleMsg.turnMetrics?.generation_tps).toBe(0);
      expect(singleMsg.turnMetrics?.tps).toBeGreaterThan(0);
    }
  });

  it('tracks live streamActiveDurationMs while ignoring >2s inter-chunk pauses', () => {
    const acc = new IncrementalChatAccumulator();
    acc.appendAll([
      {
        seq: 1,
        ts: '2026-12-01T10:00:00.000Z',
        session_id: 's3',
        type: 'session.update',
        payload: { kind: 'agent_message_chunk', text: 'First ' },
      },
      {
        seq: 2,
        ts: '2026-12-01T10:00:00.400Z',
        session_id: 's3',
        type: 'session.update',
        payload: { kind: 'agent_message_chunk', text: 'burst ' },
      },
      {
        seq: 3,
        ts: '2026-12-01T10:00:05.400Z', // 5s pause > 2s cap -> ignored
        session_id: 's3',
        type: 'session.update',
        payload: { kind: 'agent_message_chunk', text: 'after pause ' },
      },
      {
        seq: 4,
        ts: '2026-12-01T10:00:05.750Z', // +350ms active
        session_id: 's3',
        type: 'session.update',
        payload: { kind: 'agent_message_chunk', text: 'done' },
      },
    ]);
    const msg = acc.snapshot().items[0];
    expect(msg.kind).toBe('agent_message');
    if (msg.kind === 'agent_message') {
      expect(msg.streamActiveDurationMs).toBe(750);
      expect(msg.streamLastChunkAtMs).toBe(Date.parse('2026-12-01T10:00:05.750Z'));
    }
  });

  it('settles dangling tool calls cleanly on session_status parked_waiting_subagents and resumes on next chunk', () => {
    const acc = new IncrementalChatAccumulator();
    acc.append({
      seq: 1,
      ts: '2026-12-01T10:00:00Z',
      session_id: 's_coord',
      type: 'turn.started',
      payload: { turn_id: 't1', user_message: 'Run swarm' },
    });
    acc.append({
      seq: 2,
      ts: '2026-12-01T10:00:01Z',
      session_id: 's_coord',
      type: 'session.update',
      payload: { kind: 'tool_call', tool_call_id: 'tc_wait', tool_name: 'swarm_wait', title: 'Wait for workers' },
    });
    acc.append({
      seq: 3,
      ts: '2026-12-01T10:00:02Z',
      session_id: 's_coord',
      type: 'session.update',
      payload: {
        kind: 'session_status',
        status: 'idle',
        parked_waiting_subagents: true,
      },
    });

    const parkedSnap = acc.snapshot([], true);
    expect(parkedSnap.latestSessionStatus).toEqual({
      status: 'idle',
      parkedWaitingSubagents: true,
    });
    const waitTool = parkedSnap.items.find((it) => it.kind === 'tool_call');
    expect(waitTool?.kind === 'tool_call' && waitTool.status).toBe('completed');

    const entries = buildChatTimelineEntries(parkedSnap.items, false, true);
    const group = entries.find((e) => e.type === 'operation_group');
    expect(group?.type).toBe('operation_group');
    if (group?.type === 'operation_group') {
      expect(group.isActive).toBe(false);
      expect(group.isParked).toBe(true);
      expect(formatOperationSummary(group.items, false, false, true)).toContain('等待子代理响应');
    }

    // When coordinator wakes up with a new message chunk, parked clears back to running
    acc.append({
      seq: 4,
      ts: '2026-12-01T10:01:00Z',
      session_id: 's_coord',
      type: 'session.update',
      payload: { kind: 'agent_message_chunk', text: 'Workers completed!' },
    });
    expect(acc.latestSessionStatus).toEqual({
      status: 'running',
      parkedWaitingSubagents: false,
    });
  });
});
