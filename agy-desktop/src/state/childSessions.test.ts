import { describe, expect, it } from 'vitest';
import type { AgentActivity, SessionSummary } from '../types/models';
import {
  childIdsFromActivity,
  collectChildSessionIds,
  registerChildSession,
  type ChildSessionRegistry,
} from './childSessions';

function sess(id: string, activity?: AgentActivity | null): SessionSummary {
  return {
    session_id: id,
    project_id: '',
    cwd: '',
    pool: 'standard',
    title: id,
    status: 'idle',
    model: '',
    thinking_level: '',
    mode: '',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    agent_activity: activity ?? null,
    created_at: '',
    updated_at: '',
  };
}

const activity: AgentActivity = {
  subagents: [
    {
      id: 'sub_1',
      tool_call_id: 't1',
      role: 'verifier',
      type_name: 'verifier',
      model: '',
      status: 'running',
      prompt: '',
      last_update: '',
      started_at: '',
      updated_at: '',
    },
    {
      id: '',
      tool_call_id: 't2',
      role: 'no-id',
      type_name: '',
      model: '',
      status: 'done',
      prompt: '',
      last_update: '',
      started_at: '',
      updated_at: '',
    },
  ],
  swarm: {
    active: true,
    title: '',
    goal_title: '',
    goal_line: '',
    members: [
      { name: 'rust', role: '', model: '', state: 'working', task: '', last_post_seq: 0, last_post_time: '', conversation_id: 'worker_rust' },
      { name: 'self', role: '', model: '', state: 'working', task: '', last_post_seq: 0, last_post_time: '', conversation_id: 'parent' },
    ],
    threads: [],
    messages: [],
    board_head: 0,
    updated_at: '',
  },
  updated_at: '',
};

describe('child session detection', () => {
  it('extracts subagent and swarm member ids, skipping blanks and self', () => {
    expect(childIdsFromActivity(activity, 'parent').sort()).toEqual(['sub_1', 'worker_rust']);
    expect(childIdsFromActivity(null)).toEqual([]);
  });

  it('unions live activity, summary activity and the persisted registry per server', () => {
    const registry: ChildSessionRegistry = { local: { inspected_old: 'parent' }, other: { elsewhere: 'x' } };
    const ids = collectChildSessionIds(
      'local',
      [sess('parent'), sess('summary_parent', { subagents: [], swarm: { ...activity.swarm!, members: [{ ...activity.swarm!.members[0], conversation_id: 'from_summary' }] }, updated_at: '' })],
      { 'local::parent': activity },
      registry
    );
    expect([...ids].sort()).toEqual(['from_summary', 'inspected_old', 'sub_1', 'worker_rust']);
    expect(ids.has('elsewhere')).toBe(false);
    expect(ids.has('parent')).toBe(false);
  });

  it('registers children immutably and ignores self/blank ids', () => {
    const base: ChildSessionRegistry = {};
    const next = registerChildSession(base, 'local', 'child', 'parent');
    expect(next).not.toBe(base);
    expect(next.local.child).toBe('parent');
    expect(registerChildSession(next, 'local', 'child', 'parent')).toBe(next);
    expect(registerChildSession(next, 'local', 'parent', 'parent')).toBe(next);
    expect(registerChildSession(next, 'local', '  ', 'parent')).toBe(next);
  });
});
