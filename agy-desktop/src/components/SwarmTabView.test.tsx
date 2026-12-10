import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { sessionKey, useAppStore } from '../state/useAppStore';
import type { AgentActivity, SessionSummary } from '../types/models';
import { RightPane } from './RightPane';

function makeSession(overrides: Partial<SessionSummary> = {}): SessionSummary {
  return {
    session_id: 'sess_parent',
    project_id: 'proj_1',
    cwd: '/repo',
    pool: 'standard',
    title: 'Parent thread',
    status: 'idle',
    model: 'gemini-2.5-pro',
    thinking_level: 'medium',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: true,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: '2026-12-11T00:00:00Z',
    updated_at: '2026-12-11T00:00:00Z',
    ...overrides,
  };
}

describe('RightPane SwarmTabView & ChildTranscriptPanel', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('shows active-worker count badge on the Swarm tab with fallback to session counters while keeping accessible name', () => {
    const key = sessionKey('srv_1', 'sess_parent');
    useAppStore.setState({
      activeServerId: 'srv_1',
      activeSessionId: 'sess_parent',
      rightPaneOpen: true,
      rightPaneTab: 'swarm',
      sessionsByServer: {
        srv_1: [makeSession({ swarm_working_count: 2, running_subagent_count: 1 })],
      },
    });

    render(<RightPane />);
    expect(screen.getByRole('button', { name: 'Swarm' })).toBeInTheDocument();
    expect(screen.getByTestId('swarm-active-badge')).toHaveTextContent('3');

    const activity: AgentActivity = {
      updated_at: '2026-12-11T00:01:00Z',
      swarm: {
        active: true,
        title: 'Wave 5',
        goal_title: '',
        goal_line: '',
        board_head: 1,
        updated_at: '2026-12-11T00:01:00Z',
        threads: [],
        messages: [],
        members: [
          { name: 'fe-diff', role: 'ui', model: 'm', state: 'working', task: '', last_post_seq: 1, last_post_time: '', conversation_id: 'c1' },
          { name: 'verifier', role: 'qa', model: 'm', state: 'waiting', task: '', last_post_seq: 1, last_post_time: '', conversation_id: 'c2' },
        ],
      },
      subagents: [
        // Duplicate conversation_id `c1` should only be counted once.
        { id: 'c1', tool_call_id: 't1', role: 'dup', type_name: 'worker', model: 'm', status: 'running', prompt: '', last_update: '', started_at: '', updated_at: '' },
        { id: 'c3', tool_call_id: 't2', role: 'lint', type_name: 'worker', model: 'm', status: 'pending', prompt: '', last_update: '', started_at: '', updated_at: '' },
      ],
    };

    act(() => {
      useAppStore.setState({ activityBySession: { [key]: activity } });
    });
    expect(screen.getByTestId('swarm-active-badge')).toHaveTextContent('2');
  });

  it('filters Swarm members and subagents by 全部 / 运行中 / 异常 and offers a resettable empty state', () => {
    const key = sessionKey('srv_1', 'sess_parent');
    const activity: AgentActivity = {
      updated_at: '2026-12-11T00:01:00Z',
      swarm: {
        active: true,
        title: 'Build Swarm',
        goal_title: '',
        goal_line: '',
        board_head: 0,
        updated_at: '2026-12-11T00:01:00Z',
        threads: [],
        messages: [],
        members: [
          { name: 'alpha', role: 'dev', model: 'm', state: 'working', task: 'coding', last_post_seq: 1, last_post_time: '', conversation_id: 'c_a' },
          { name: 'beta', role: 'dev', model: 'm', state: 'waiting', task: 'idle', last_post_seq: 1, last_post_time: '', conversation_id: 'c_b' },
        ],
      },
      subagents: [
        { id: 'sub_ok', tool_call_id: 't1', role: 'scout', type_name: 'agent', model: 'm', status: 'completed', prompt: '', last_update: '', started_at: '', updated_at: '' },
      ],
    };

    useAppStore.setState({
      activeServerId: 'srv_1',
      activeSessionId: 'sess_parent',
      rightPaneOpen: true,
      rightPaneTab: 'swarm',
      activityBySession: { [key]: activity },
    });

    render(<RightPane />);
    const filterBar = screen.getByTestId('swarm-status-filters');
    fireEvent.click(within(filterBar).getByRole('button', { name: /运行中/ }));
    expect(screen.getByTestId('swarm-member-alpha')).toBeInTheDocument();
    expect(screen.queryByTestId('swarm-member-beta')).toBeNull();
    expect(screen.queryByTestId('subagent-card-sub_ok')).toBeNull();

    fireEvent.click(within(filterBar).getByRole('button', { name: /^异常$/ }));
    const empty = screen.getByTestId('swarm-filter-empty');
    fireEvent.click(within(empty).getByRole('button', { name: '显示全部' }));
    expect(screen.getByTestId('swarm-member-alpha')).toBeInTheDocument();
    expect(screen.getByTestId('swarm-member-beta')).toBeInTheDocument();
    expect(screen.getByTestId('subagent-card-sub_ok')).toBeInTheDocument();
  });

  it('copies the latest non-empty agent reply in ChildTranscriptPanel and clears timer cleanly on unmount', async () => {
    vi.useFakeTimers();
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    const childKey = sessionKey('srv_1', 'sess_child');
    useAppStore.setState({
      activeServerId: 'srv_1',
      activeSessionId: 'sess_parent',
      rightPaneOpen: true,
      rightPaneTab: 'swarm',
      childInspector: {
        serverId: 'srv_1',
        parentSessionId: 'sess_parent',
        sessionId: 'sess_child',
        title: '@fe-diff',
        role: 'engineer',
        loading: false,
        error: null,
      },
      chatItemsBySession: {
        [childKey]: [
          { kind: 'agent_message', id: 'm1', seq: 1, timestamp: '', text: 'Earlier reply', isStreaming: false },
          { kind: 'user_message', id: 'm2', seq: 2, timestamp: '', turnId: 't2', text: 'Follow up', attachments: [] },
          { kind: 'agent_message', id: 'm3', seq: 3, timestamp: '', text: '  Final verified reply  ', isStreaming: false },
          { kind: 'agent_message', id: 'm4', seq: 4, timestamp: '', text: '   ', isStreaming: true },
        ],
      },
    });

    const clearTimeoutSpy = vi.spyOn(globalThis, 'clearTimeout');
    const { unmount } = render(<RightPane />);
    const copyBtn = screen.getByRole('button', { name: 'Copy latest reply' });
    expect(copyBtn.className).toContain('whitespace-nowrap');

    await act(async () => {
      fireEvent.click(copyBtn);
    });
    expect(writeText).toHaveBeenCalledWith('Final verified reply');
    expect(copyBtn).toHaveTextContent('已复制');

    unmount();
    expect(clearTimeoutSpy).toHaveBeenCalled();
  });
});
