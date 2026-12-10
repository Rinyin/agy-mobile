import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient } from '../api/bridgeClient';
import { filterVirtualMentions, formatDiffContextBlock } from '../lib/mentionSearch';
import { useAppStore } from '../state/useAppStore';
import type { ContextUsage } from '../types/models';
import { Composer } from './Composer';

function makeUsage(percent: number, used = Math.round(percent * 1000)): ContextUsage {
  return {
    used_tokens: used,
    context_window_size: 100_000,
    raw_context_window_size: 100_000,
    usage_percent: percent,
    input_tokens: used,
    output_tokens: 0,
    cached_read_tokens: 0,
    cached_write_tokens: 0,
    thought_tokens: 0,
    total_tokens: used,
    updated_at: '2026-12-11T00:00:00Z',
  };
}

function seedLiveComposer(usage: ContextUsage | null) {
  useAppStore.getState().dispose();
  localStorage.clear();
  const sendPromptSpy = vi.fn().mockResolvedValue(true);
  const pushToastSpy = vi.fn();
  useAppStore.setState({
    demoMode: false,
    activeServerId: 'local',
    activeSessionId: 'sess_w5',
    servers: [
      {
        id: 'local',
        isLocal: true,
        name: 'PC',
        baseUrl: 'http://127.0.0.1:18787',
        remoteUrl: '',
        token: 'tok_w5',
        bypassProxy: true,
        pairingUri: '',
        connectionState: 'connected',
        latencyMs: 1,
        platform: 'linux',
        info: null,
        proxyStatus: null,
        lastAckedSeq: 0,
        error: null,
      },
    ],
    projectsByServer: {
      local: [
        {
          id: 'proj_1',
          name: 'agy-mobile',
          path: '/repo/agy-mobile',
          git_branch: 'dev',
          dirty_count: 1,
          active_sessions: 1,
        },
      ],
    },
    sessionsByServer: {
      local: [
        {
          session_id: 'sess_w5',
          project_id: 'proj_1',
          cwd: '/repo/agy-mobile/.worktrees/wt-5',
          pool: 'standard',
          title: 'Wave 5 Composer',
          status: 'idle',
          model: 'm1',
          thinking_level: 'medium',
          mode: 'default',
          subagent_count: 0,
          running_subagent_count: 0,
          has_swarm: false,
          swarm_working_count: 0,
          swarm_member_count: 0,
          created_at: '2026-12-11T00:00:00Z',
          updated_at: '2026-12-11T00:00:00Z',
        },
      ],
    },
    contextUsageBySession: usage ? { 'local::sess_w5': usage } : {},
    sendPrompt: sendPromptSpy,
    pushToast: pushToastSpy,
    searchWorkspaceFiles: vi.fn().mockResolvedValue({
      project_id: 'proj_1',
      path: '',
      files: [],
      total: 0,
      truncated: false,
    }),
  });
  return { sendPromptSpy, pushToastSpy };
}

describe('formatDiffContextBlock & filterVirtualMentions', () => {
  it('filters @diff/@staged triggers and returns null on empty diffs', () => {
    expect(filterVirtualMentions('').map((o) => o.kind)).toEqual(['diff', 'staged']);
    expect(filterVirtualMentions('dif').map((o) => o.kind)).toEqual(['diff']);
    expect(filterVirtualMentions('stg').map((o) => o.kind)).toEqual(['staged']);
    expect(filterVirtualMentions('xyz')).toEqual([]);
    expect(formatDiffContextBlock('diff', '   \n\t ')).toBeNull();
  });

  it('truncates diffs exceeding char/line bounds cleanly with an explicit notice and safe fence', () => {
    const raw = Array.from({ length: 12 }, (_, i) => '+line-' + i + '-```code```').join('\n');
    const formatted = formatDiffContextBlock('staged', raw, { maxLines: 5, maxChars: 60 });
    expect(formatted).not.toBeNull();
    expect(formatted!.truncated).toBe(true);
    expect(formatted!.omittedChars).toBeGreaterThan(0);
    expect(formatted!.omittedLines).toBeGreaterThan(0);
    expect(formatted!.block.startsWith('````diff staged\n')).toBe(true);
    expect(formatted!.block).toContain('... (truncated,');
    expect(formatted!.block.trimEnd().endsWith('````')).toBe(true);
  });
});

describe('Composer Wave 5 virtual @diff/@staged inserts and /compact pill', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('fetches worktree-scoped @staged diff, splices fenced block on non-empty, and toasts on empty @diff', async () => {
    const { pushToastSpy } = seedLiveComposer(makeUsage(42));
    const diffSpy = vi
      .spyOn(bridgeClient, 'getGitDiff')
      .mockResolvedValueOnce({
        path: '',
        staged: true,
        diff: 'diff --git a/a.ts b/a.ts\n+export const ok = 1;\n',
      })
      .mockResolvedValueOnce({
        path: '',
        staged: false,
        diff: '   ',
      });

    render(<Composer />);
    const textarea = screen.getByRole('textbox') as HTMLTextAreaElement;

    fireEvent.change(textarea, { target: { value: 'Review @sta', selectionStart: 11 } });
    fireEvent.mouseDown(screen.getByTestId('virtual-mention-staged'));

    await waitFor(() => {
      expect(textarea.value).toContain('```diff staged');
      expect(textarea.value).toContain('+export const ok = 1;');
    });
    expect(diffSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'local' }),
      'proj_1',
      { staged: true, worktreePath: '/repo/agy-mobile/.worktrees/wt-5' }
    );

    fireEvent.change(textarea, { target: { value: '@dif', selectionStart: 4 } });
    fireEvent.mouseDown(screen.getByTestId('virtual-mention-diff'));

    await waitFor(() => {
      expect(pushToastSpy).toHaveBeenCalledWith(
        expect.objectContaining({ kind: 'info', title: '工作区暂无未暂存变更' })
      );
    });
  });

  it('shows inline /compact pill only at >=80% and renders stale ~% until context_usage updates', async () => {
    const { sendPromptSpy } = seedLiveComposer(makeUsage(79));
    render(<Composer />);

    expect(screen.queryByTestId('high-context-compact-pill')).not.toBeInTheDocument();

    act(() => {
      useAppStore.setState({ contextUsageBySession: { 'local::sess_w5': makeUsage(84) } });
    });
    const pill = screen.getByTestId('high-context-compact-pill');
    expect(pill).toHaveTextContent('/compact');

    fireEvent.click(pill);
    expect(sendPromptSpy).toHaveBeenCalledWith('/compact', 'auto');
    expect(screen.queryByTestId('high-context-compact-pill')).not.toBeInTheDocument();
    expect(screen.getByTestId('context-usage-stale')).toHaveTextContent('~84%');

    // Once updated context telemetry arrives from bridge, stale indicator clears
    act(() => {
      useAppStore.setState({ contextUsageBySession: { 'local::sess_w5': makeUsage(38) } });
    });
    await waitFor(() => {
      expect(screen.queryByTestId('context-usage-stale')).not.toBeInTheDocument();
    });
    expect(screen.getByText('38%')).toBeInTheDocument();
  });
});
