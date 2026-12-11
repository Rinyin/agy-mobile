import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  IncrementalChatAccumulator,
  buildChatTimelineEntries,
  classifyToolKind,
  extractToolFilePath,
  formatOperationSummary,
  getToolCallTiming,
} from '../state/chatAccumulator';
import { useAppStore } from '../state/useAppStore';
import type { ChatItem, CheckpointInfo, PendingPermission } from '../types/models';
import { ChatCanvas } from './ChatCanvas';
import { Composer } from './Composer';
import { DiffStatLabel } from './DiffStatLabel';
import { PermissionBar } from './PermissionBar';
import { CheckpointInlinePanel, TimelineEntryView } from './TimelineItems';

function makePerm(id: string, title: string, diffPreview?: string): PendingPermission {
  return {
    req_id: id,
    session_id: 'sess_1',
    server_id: 'local',
    tool_name: 'run_command',
    title,
    summary: `Run ${title}`,
    command_or_path: `echo ${id}`,
    diff_preview: diffPreview ?? null,
    risk_level: 'high',
    options: [
      {
        option_id: 'allow_once',
        label: 'Allow Once',
        kind: 'allow_once',
        ...(id === 'p1' ? { security_warning: 'Modifies workspace files' } : {}),
      },
      { option_id: 'reject_once', label: 'Reject', kind: 'reject_once' },
    ],
    created_at: '2026-12-10T00:00:00Z',
  };
}

describe('DiffStatLabel', () => {
  it('renders compact counts and accessible aria-label', () => {
    render(<DiffStatLabel additions={1250} deletions={11} filesChanged={3} />);
    const el = screen.getByLabelText('+1250 additions, -11 deletions across 3 files');
    expect(el).toHaveTextContent('+1.3k');
    expect(el).toHaveTextContent('-11');
    expect(el).toHaveTextContent('3 文件');
  });
});

describe('OperationGroupRow, tool durations, file path opening, and copy actions', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('auto-expands failed tool groups, shows duration & clickable file chip, copies input/output, and blocks .gemini path extraction', async () => {
    const acc = new IncrementalChatAccumulator();
    acc.appendAll([
      {
        seq: 1,
        ts: '2026-12-10T00:00:00.000Z',
        session_id: 's1',
        type: 'session.update',
        payload: {
          kind: 'tool_call',
          tool_call_id: 't_read',
          tool_name: 'read_file',
          title: 'Read src/App.tsx',
          input: { Path: 'src/App.tsx' },
        },
      },
      {
        seq: 2,
        ts: '2026-12-10T00:00:01.200Z',
        session_id: 's1',
        type: 'session.update',
        payload: {
          kind: 'tool_call_update',
          tool_call_id: 't_read',
          status: 'completed',
          combinedOutput: 'export function App() {}',
        },
      },
      {
        seq: 3,
        ts: '2026-12-10T00:00:01.200Z',
        session_id: 's1',
        type: 'session.update',
        payload: {
          kind: 'tool_call',
          tool_call_id: 't_cmd',
          tool_name: 'run_command',
          title: 'Run vitest',
          status: 'failed',
          output: 'exit status 1',
        },
      },
      {
        seq: 4,
        ts: '2026-12-10T00:00:03.400Z',
        session_id: 's1',
        type: 'turn.checkpoint',
        payload: {
          turn_id: 'turn_1',
          ref: 'refs/tern/checkpoints/s1/turn_1',
          commit: 'deadbeef1234',
          base_commit: '000011112222',
          files_changed: 2,
          additions: 14,
          deletions: 3,
        },
      },
    ]);

    const snap = acc.snapshot([], true);
    expect(snap.checkpoints).toHaveLength(1);
    const readItem = snap.items[0];
    expect(readItem.kind).toBe('tool_call');
    if (readItem.kind === 'tool_call') {
      expect(classifyToolKind(readItem.toolName)).toBe('read');
      expect(getToolCallTiming(readItem).completedAtMs).toBe(Date.parse('2026-12-10T00:00:01.200Z'));
      expect(readItem.output).toBe('export function App() {}');
    }

    const geminiTool: Extract<ChatItem, { kind: 'tool_call' }> = {
      kind: 'tool_call',
      id: 'g1',
      seq: 9,
      timestamp: '',
      toolCallId: 'g1',
      toolName: 'read_file',
      title: 'Read /home/user/.gemini./creds.json',
      status: 'failed',
      inputSummary: '{"path":"/home/user/.gemini/oauth_creds.json"}',
      output: '',
      diffPreview: null,
    };
    expect(extractToolFilePath(geminiTool)).toBeNull();

    const entries = buildChatTimelineEntries(snap.items, false);
    expect(entries).toHaveLength(1);
    const group = entries[0];
    expect(group.type).toBe('operation_group');
    if (group.type === 'operation_group') {
      const summary = formatOperationSummary(group.items, false, true);
      expect(summary).toContain('1 read');
      expect(summary).toContain('1 cmd');
      expect(summary).toContain('1.2s');
    }

    const onOpenFileLink = vi.fn();
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    render(<TimelineEntryView entry={group} onOpenFileLink={onOpenFileLink} />);
    // Failed group starts expanded without user click
    expect(screen.getByTestId('operation-group-body')).toBeInTheDocument();
    expect(screen.getByTestId('tool-duration-t_read')).toHaveTextContent('1.2s');

    fireEvent.click(screen.getByRole('button', { name: 'Open src/App.tsx' }));
    expect(onOpenFileLink).toHaveBeenCalledWith('src/App.tsx');

    fireEvent.click(screen.getByRole('button', { name: /Read src\/App\.tsx/ }));
    fireEvent.click(screen.getByRole('button', { name: 'Copy input' }));
    fireEvent.click(screen.getByRole('button', { name: 'Copy output' }));
    expect(writeText).toHaveBeenCalledWith('export function App() {}');
  });
});

describe('CheckpointInlinePanel', () => {
  const cp: CheckpointInfo = {
    turn_id: 'turn_7',
    ref: 'refs/tern/checkpoints/s1/turn_7',
    commit: '1234567890abcdef',
    base_commit: 'abcdef1234567890',
    files_changed: 1,
    additions: 8,
    deletions: 2,
    created_at: '2026-12-10T00:00:00Z',
  };

  it('loads checkpoint diff lazily and guards restore behind two-step inline confirmation', async () => {
    const loadDiff = vi.fn().mockResolvedValue({
      turn_id: 'turn_7',
      base_commit: cp.base_commit,
      commit: cp.commit,
      files_changed: 1,
      additions: 8,
      deletions: 2,
      diff: 'diff --git a/a.ts b/a.ts\n+const ok = true;',
      truncated: false,
    });
    const restore = vi.fn().mockResolvedValue({
      restored_turn_id: 'turn_7',
      undo_turn_id: 'pre_restore_123',
      commit: cp.commit,
    });

    const { rerender } = render(
      <CheckpointInlinePanel
        checkpoint={cp}
        isSessionActive
        onLoadCheckpointDiff={loadDiff}
        onRestoreCheckpoint={restore}
      />
    );

    fireEvent.click(screen.getByTestId('checkpoint-chip-turn_7'));
    await waitFor(() => {
      expect(loadDiff).toHaveBeenCalledWith('turn_7');
      expect(screen.getByText('+const ok = true;')).toBeInTheDocument();
    });
    expect(screen.getByRole('button', { name: 'Restore files to this checkpoint' })).toBeDisabled();

    rerender(
      <CheckpointInlinePanel
        checkpoint={cp}
        isSessionActive={false}
        onLoadCheckpointDiff={loadDiff}
        onRestoreCheckpoint={restore}
      />
    );

    fireEvent.click(screen.getByRole('button', { name: 'Restore files to this checkpoint' }));
    expect(restore).not.toHaveBeenCalled();
    expect(screen.getByTestId('checkpoint-restore-confirm-turn_7')).toHaveTextContent('pre_restore');
    fireEvent.click(screen.getByRole('button', { name: '确认恢复' }));
    await waitFor(() => expect(restore).toHaveBeenCalledWith('turn_7'));
  });
});

describe('PermissionBar pager, diff reset, and Allow All confirmation', () => {
  it('pages across pending permissions, resets diffExpanded when req_id changes, and requires click confirmation for Allow All', async () => {
    const onRespond = vi.fn().mockResolvedValue(undefined);
    const onAllowAll = vi.fn().mockResolvedValue(undefined);
    const perms = [
      makePerm('p1', 'Edit config', '@@ -1 +1 @@\n-old\n+new'),
      makePerm('p2', 'Delete temp', '@@ -1 +0 @@\n-tmp'),
    ];

    render(
      <PermissionBar
        permissions={perms}
        sessionId="sess_1"
        onRespond={onRespond}
        onAllowAllInSession={onAllowAll}
      />
    );

    expect(screen.getByTestId('permission-pager')).toHaveTextContent('1 / 2');
    expect(screen.getByText('Modifies workspace files')).toBeInTheDocument();

    fireEvent.click(screen.getByText('Inspect diff preview'));
    expect(screen.getByText('Hide diff preview')).toBeInTheDocument();

    // Switching to request 2 collapses diff preview cleanly
    fireEvent.click(screen.getByRole('button', { name: 'Next permission' }));
    expect(screen.getByTestId('permission-pager')).toHaveTextContent('2 / 2');
    expect(screen.getByText('Delete temp')).toBeInTheDocument();
    expect(screen.getByText('Inspect diff preview')).toBeInTheDocument();

    // Allow All opens two-step confirm focused on Cancel and never invokes on first click or Enter
    fireEvent.click(screen.getByRole('button', { name: 'Allow All in Session' }));
    expect(onAllowAll).not.toHaveBeenCalled();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Cancel' }));

    const confirmBtn = screen.getByRole('button', { name: 'Confirm Allow All' });
    fireEvent.keyDown(confirmBtn, { key: 'Enter' });
    expect(onAllowAll).not.toHaveBeenCalled();

    fireEvent.click(confirmBtn);
    await waitFor(() => expect(onAllowAll).toHaveBeenCalledWith(perms[1]));
  });
});

describe('ChatCanvas dynamic jump pill', () => {
  it('morphs scroll-to-bottom pill into Jump to approval when scrolled up with pending permission', () => {
    useAppStore.getState().dispose();
    useAppStore.setState({
      demoMode: true,
      activeServerId: 'local',
      activeSessionId: 'sess_1',
      sessionsByServer: {
        local: [
          {
            session_id: 'sess_1',
            project_id: 'proj_1',
            cwd: '/repo',
            pool: 'standard',
            title: 'Test Thread',
            status: 'waiting_permission',
            model: 'm',
            thinking_level: 'medium',
            mode: 'default',
            subagent_count: 0,
            running_subagent_count: 0,
            has_swarm: false,
            swarm_working_count: 0,
            swarm_member_count: 0,
            created_at: '2026-12-10T00:00:00Z',
            updated_at: '2026-12-10T00:00:00Z',
          },
        ],
      },
      chatItemsBySession: {
        'local::sess_1': [
          {
            kind: 'user_message',
            id: 'u1',
            seq: 1,
            timestamp: '2026-12-10T00:00:00Z',
            turnId: 't1',
            text: 'Run script',
            attachments: [],
          },
          {
            kind: 'agent_message',
            id: 'a1',
            seq: 2,
            timestamp: '2026-12-10T00:00:01Z',
            text: 'Working on it.',
            isStreaming: false,
          },
        ],
      },
      pendingPermissions: [makePerm('p1', 'Approve command')],
      checkpointsBySession: {},
    });

    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    Object.defineProperty(scroller, 'scrollHeight', { configurable: true, value: 1200 });
    Object.defineProperty(scroller, 'clientHeight', { configurable: true, value: 400 });
    Object.defineProperty(scroller, 'scrollTop', { configurable: true, writable: true, value: 100 });
    fireEvent.scroll(scroller);

    expect(screen.getByTestId('jump-to-approval-pill')).toHaveTextContent('Jump to approval');
  });

  it('follows streaming updates while pinned at bottom, stops once scrolled up, and re-pins on local prompt send', () => {
    const origRO = globalThis.ResizeObserver;
    const roCallbacks: Array<() => void> = [];
    globalThis.ResizeObserver = class {
      constructor(cb: ResizeObserverCallback) {
        roCallbacks.push(() => cb([], this as unknown as ResizeObserver));
      }
      observe() {}
      unobserve() {}
      disconnect() {}
    };

    try {
      useAppStore.getState().dispose();
      const baseSession = {
        session_id: 'sess_stream',
        project_id: 'proj_1',
        cwd: '/repo',
        pool: 'standard',
        title: 'Streaming Thread',
        status: 'running' as const,
        model: 'm',
        thinking_level: 'medium',
        mode: 'default',
        subagent_count: 0,
        running_subagent_count: 0,
        has_swarm: false,
        swarm_working_count: 0,
        swarm_member_count: 0,
        created_at: '2026-12-11T00:00:00Z',
        updated_at: '2026-12-11T00:00:00Z',
      };
      const initialItems: ChatItem[] = [
        {
          kind: 'user_message',
          id: 'u1',
          seq: 1,
          timestamp: '2026-12-11T00:00:00Z',
          turnId: 't1',
          text: 'Write a long answer',
          attachments: [],
        },
        {
          kind: 'agent_message',
          id: 'a1',
          seq: 2,
          timestamp: '2026-12-11T00:00:01Z',
          text: 'Starting answer...',
          isStreaming: true,
          streamStartedAtMs: 1_000,
          streamActiveDurationMs: 200,
          streamLastChunkAtMs: 1_200,
        },
      ];

      useAppStore.setState({
        demoMode: true,
        activeServerId: 'local',
        activeSessionId: 'sess_stream',
        sessionsByServer: { local: [baseSession] },
        chatItemsBySession: { 'local::sess_stream': initialItems },
        pendingPermissions: [],
        checkpointsBySession: {},
      });

      const { container } = render(<ChatCanvas />);
      const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;

      let mockScrollHeight = 400;
      const mockClientHeight = 400;
      let currentScrollTop = 0;
      const scrollTopSetter = vi.fn((v: number) => {
        currentScrollTop = v;
      });
      Object.defineProperty(scroller, 'scrollHeight', {
        configurable: true,
        get: () => mockScrollHeight,
      });
      Object.defineProperty(scroller, 'clientHeight', {
        configurable: true,
        get: () => mockClientHeight,
      });
      Object.defineProperty(scroller, 'scrollTop', {
        configurable: true,
        get: () => currentScrollTop,
        set: scrollTopSetter,
      });

      // Stream grows content past viewport while already pinned at the bottom (400/400/0) -> auto-follows
      mockScrollHeight = 960;
      act(() => {
        useAppStore.setState({
          chatItemsBySession: {
            'local::sess_stream': [
              initialItems[0],
              {
                ...(initialItems[1] as Extract<ChatItem, { kind: 'agent_message' }>),
                text: 'Starting answer...\n'.repeat(20),
              },
            ],
          },
        });
      });
      expect(scrollTopSetter).toHaveBeenCalledWith(960);
      expect(currentScrollTop).toBe(960);
      expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();

      // User scrolls up to inspect earlier content -> unpins immediately
      fireEvent.wheel(scroller, { deltaY: -120 });
      currentScrollTop = 0;
      fireEvent.scroll(scroller);
      scrollTopSetter.mockClear();

      // Further streaming output while reading above must NOT force-scroll
      mockScrollHeight = 1120;
      act(() => {
        useAppStore.setState({
          chatItemsBySession: {
            'local::sess_stream': [
              initialItems[0],
              {
                ...(initialItems[1] as Extract<ChatItem, { kind: 'agent_message' }>),
                text: 'Starting answer...\n'.repeat(30),
              },
            ],
          },
        });
      });
      expect(scrollTopSetter).not.toHaveBeenCalled();
      expect(currentScrollTop).toBe(0);
      // Calm jump-to-bottom pill surfaces automatically with unread count
      expect(screen.getByTestId('scroll-to-bottom-pill')).toBeInTheDocument();
      expect(screen.getByTestId('scroll-unread-count')).toHaveTextContent('1');

      // ResizeObserver growth while scrolled up must also NOT force-scroll
      mockScrollHeight = 1200;
      act(() => {
        roCallbacks.forEach((fn) => fn());
      });
      expect(scrollTopSetter).not.toHaveBeenCalled();
      expect(currentScrollTop).toBe(0);

      // Explicit local optimistic prompt send DOES scroll to bottom and re-pin
      act(() => {
        useAppStore.setState({
          chatItemsBySession: {
            'local::sess_stream': [
              ...useAppStore.getState().chatItemsBySession['local::sess_stream'],
              {
                kind: 'user_message',
                id: 'opt_local_send_1',
                seq: Number.MAX_SAFE_INTEGER - 1,
                timestamp: '2026-12-11T00:00:05Z',
                turnId: '',
                text: 'Follow up question',
                attachments: [],
              },
            ],
          },
        });
      });
      expect(scrollTopSetter).toHaveBeenCalledWith(1200);
      expect(currentScrollTop).toBe(1200);
      expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();

      // Switching to an unhydrated session and scrolling manually cancels pending initial hydration scroll
      scrollTopSetter.mockClear();
      currentScrollTop = 0;
      act(() => {
        useAppStore.setState({
          activeSessionId: 'sess_async',
          sessionsByServer: {
            local: [baseSession, { ...baseSession, session_id: 'sess_async', status: 'idle' }],
          },
          chatItemsBySession: {
            'local::sess_stream': useAppStore.getState().chatItemsBySession['local::sess_stream'],
          },
        });
      });
      fireEvent.scroll(scroller);
      mockScrollHeight = 1400;
      act(() => {
        useAppStore.setState({
          chatItemsBySession: {
            'local::sess_stream': useAppStore.getState().chatItemsBySession['local::sess_stream'],
            'local::sess_async': [
              {
                kind: 'user_message',
                id: 'u_hist',
                seq: 1,
                timestamp: '2026-12-11T00:00:00Z',
                turnId: 't_hist',
                text: 'Hydrated prompt',
                attachments: [],
              },
            ],
          },
        });
      });
      expect(scrollTopSetter).not.toHaveBeenCalled();
    } finally {
      globalThis.ResizeObserver = origRO;
    }
  });
});

describe('Completed TPS badges do not fall back to overall TPS when generation_ms < 150', () => {
  it('omits primary tok/s in TimelineItems when generation_ms < 150 while keeping overall TPS labeled in tooltip', () => {
    const item: Extract<ChatItem, { kind: 'agent_message' }> = {
      kind: 'agent_message',
      id: 'a_short',
      seq: 5,
      timestamp: '2026-12-11T00:00:05Z',
      text: 'Quick reply',
      isStreaming: false,
      turnMetrics: {
        has_usage: true,
        duration_ms: 6_200,
        ttft_ms: 6_100,
        generation_ms: 80,
        input_tokens: 11_250,
        output_tokens: 33,
        thought_tokens: 31,
        cached_read_tokens: 0,
        cached_write_tokens: 0,
        uncached_input_tokens: 11_250,
        total_tokens: 11_283,
        tps: 5.32,
        generation_tps: 412.5,
        cache_hit_percent: 0,
        cache_saved_tokens: 0,
      },
    };

    render(<TimelineEntryView entry={{ type: 'single', stableKey: 'a_short', item }} />);
    const footer = screen.getByTestId('turn-metrics-footer');
    expect(footer).not.toHaveTextContent('tok/s');
    expect(footer).toHaveTextContent('6.2s');
    expect(footer.getAttribute('title')).toContain('5.3 tok/s (overall)');
    expect(footer.getAttribute('title')).not.toContain('(gen)');
  });

  it('omits primary tok/s fallback in Composer badge and shows Overall TPS clearly in popover', () => {
    useAppStore.getState().dispose();
    useAppStore.setState({
      demoMode: true,
      activeServerId: 'local',
      activeSessionId: 'sess_tps',
      sessionsByServer: {
        local: [
          {
            session_id: 'sess_tps',
            project_id: 'proj_1',
            cwd: '/repo',
            pool: 'standard',
            title: 'TPS session',
            status: 'idle',
            model: 'm',
            thinking_level: 'medium',
            mode: 'default',
            subagent_count: 0,
            running_subagent_count: 0,
            has_swarm: false,
            swarm_working_count: 0,
            swarm_member_count: 0,
            created_at: '2026-12-11T00:00:00Z',
            updated_at: '2026-12-11T00:00:00Z',
            metrics: {
              turn_count: 1,
              total_input_tokens: 11_250,
              total_output_tokens: 33,
              total_thought_tokens: 31,
              total_cached_read_tokens: 0,
              total_cached_write_tokens: 0,
              total_uncached_input_tokens: 11_250,
              total_tokens: 11_283,
              total_duration_ms: 6_200,
              total_generation_ms: 0,
              last_tps: 5.32,
              last_generation_tps: 0,
              avg_tps: 5.32,
              avg_generation_tps: 0,
              last_ttft_ms: 6_100,
              last_cache_hit_percent: 0,
              cache_hit_percent: 0,
            },
          },
        ],
      },
      contextUsageBySession: {},
      metricsBySession: {},
    });

    render(<Composer />);
    const btn = screen.getByRole('button', { name: 'Context and performance analytics' });
    // Must NOT fall back to 5.3 tok/s in primary pill
    expect(btn).toHaveTextContent('统计');
    expect(btn).not.toHaveTextContent('5.3 tok/s');

    fireEvent.click(btn);
    const popover = screen.getByTestId('context-popover');
    expect(popover).toHaveTextContent('Overall TPS');
    expect(popover).toHaveTextContent('5.3 tok/s');
  });
});
