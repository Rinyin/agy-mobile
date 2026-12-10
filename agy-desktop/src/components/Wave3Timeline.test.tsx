import { useRef } from 'react';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { savePromptSnippets } from '../lib/promptSnippets';
import { gitBranchCacheKey, useAppStore } from '../state/useAppStore';
import type { CheckpointInfo, PendingPermission } from '../types/models';
import { ChatCanvas } from './ChatCanvas';
import { Composer } from './Composer';
import { ConversationFindBar, OPEN_FIND_EVENT } from './ConversationFindBar';
import { PermissionBar } from './PermissionBar';
import { TurnOutlineRail, type TurnOutlineItem } from './TurnOutlineRail';

function makePermission(overrides?: Partial<PendingPermission>): PendingPermission {
  return {
    req_id: 'req_w3_1',
    server_id: 'local',
    session_id: 'sess_w3',
    tool_name: 'run_command',
    title: 'Run test suite',
    summary: 'Execute Vitest in worktree',
    command_or_path: 'npm test',
    diff_preview: null,
    risk_level: 'high',
    created_at: '2026-12-11T00:00:00Z',
    options: [
      { option_id: 'allow_once', label: 'Allow Once', kind: 'allow_once' },
      { option_id: 'allow_always', label: 'Allow All in Session', kind: 'allow_always' },
      { option_id: 'reject_once', label: 'Reject', kind: 'reject_once' },
    ],
    ...overrides,
  };
}

function FindBarHarness() {
  const ref = useRef<HTMLDivElement>(null);
  return (
    <div>
      <ConversationFindBar containerRef={ref} sessionId="sess_find" contentVersion={1} />
      <div ref={ref}>
        <section data-turn-section="" data-turn-key="t1">
          <div data-find-item="" data-testid="row-1">
            Alpha parser fixed a regression
          </div>
          <div data-find-item="" data-testid="row-2">
            Second ALPHA mention here
          </div>
        </section>
        <section data-turn-section="" data-turn-key="t2">
          <div data-find-item="" data-testid="row-3">
            Final alpha summary
          </div>
        </section>
      </div>
    </div>
  );
}

describe('ConversationFindBar', () => {
  it('opens on tern:open-find, cycles matches without mutating DOM, honors IME guard, and stops Esc propagation', () => {
    const scrollIntoView = vi.fn();
    Element.prototype.scrollIntoView = scrollIntoView;
    const windowKeySpy = vi.fn();
    window.addEventListener('keydown', windowKeySpy);

    try {
      render(<FindBarHarness />);
      expect(screen.queryByTestId('conversation-find-bar')).not.toBeInTheDocument();

      act(() => {
        window.dispatchEvent(new CustomEvent(OPEN_FIND_EVENT));
      });
      const input = screen.getByLabelText('Find in conversation input');
      expect(input).toBeInTheDocument();

      fireEvent.change(input, { target: { value: 'alpha' } });
      expect(screen.getByTestId('conversation-find-count')).toHaveTextContent('1 / 3');
      expect(screen.getByTestId('row-1')).toHaveAttribute('data-find-active', 'true');
      expect(screen.getByTestId('row-1').textContent).toBe('Alpha parser fixed a regression');

      // IME Enter does not advance match index
      fireEvent.keyDown(input, { key: 'Enter', isComposing: true, keyCode: 229 });
      expect(screen.getByTestId('conversation-find-count')).toHaveTextContent('1 / 3');

      fireEvent.keyDown(input, { key: 'Enter' });
      expect(screen.getByTestId('conversation-find-count')).toHaveTextContent('2 / 3');
      expect(screen.getByTestId('row-2')).toHaveAttribute('data-find-active', 'true');
      expect(screen.getByTestId('row-1')).not.toHaveAttribute('data-find-active');

      fireEvent.keyDown(input, { key: 'Enter', shiftKey: true });
      expect(screen.getByTestId('conversation-find-count')).toHaveTextContent('1 / 3');

      fireEvent.keyDown(input, { key: 'Enter', shiftKey: true });
      expect(screen.getByTestId('conversation-find-count')).toHaveTextContent('3 / 3');
      expect(screen.getByTestId('row-3')).toHaveAttribute('data-find-active', 'true');

      fireEvent.change(input, { target: { value: 'nonexistent-token' } });
      expect(screen.getByTestId('conversation-find-count')).toHaveTextContent('0 / 0');

      // Esc closes bar, cleans active attribute, and does not bubble to window
      windowKeySpy.mockClear();
      fireEvent.keyDown(input, { key: 'Escape' });
      expect(screen.queryByTestId('conversation-find-bar')).not.toBeInTheDocument();
      expect(screen.getByTestId('row-3')).not.toHaveAttribute('data-find-active');
      expect(windowKeySpy).not.toHaveBeenCalled();
    } finally {
      window.removeEventListener('keydown', windowKeySpy);
    }
  });
});

describe('PermissionBar deduplicated Allow All and ACP allow_always guard', () => {
  it('renders only one Allow All button when both onAllowAllInSession and ACP allow_always exist', async () => {
    const onRespond = vi.fn().mockResolvedValue(undefined);
    const onAllowAll = vi.fn().mockResolvedValue(undefined);
    const perm = makePermission();

    render(
      <PermissionBar
        permissions={[perm]}
        sessionId="sess_w3"
        onRespond={onRespond}
        onAllowAllInSession={onAllowAll}
      />
    );

    const allowAllButtons = screen.getAllByRole('button', { name: /Allow All/i });
    expect(allowAllButtons).toHaveLength(1);
    expect(screen.getByRole('button', { name: 'Allow Once' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Reject' })).toBeInTheDocument();

    fireEvent.click(allowAllButtons[0]);
    expect(onAllowAll).not.toHaveBeenCalled();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Cancel' }));
    fireEvent.keyDown(screen.getByRole('button', { name: 'Confirm Allow All' }), { key: 'Enter' });
    expect(onAllowAll).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'Confirm Allow All' }));
    await waitFor(() => expect(onAllowAll).toHaveBeenCalledWith(perm));
    expect(onRespond).not.toHaveBeenCalled();
  });

  it('routes standalone ACP allow_always option through inline two-step confirmation', async () => {
    const onRespond = vi.fn().mockResolvedValue(undefined);
    const perm = makePermission({
      options: [
        { option_id: 'allow_once', label: 'Allow Once', kind: 'allow_once' },
        { option_id: 'allow_always', label: 'Allow Always', kind: 'allow_always' },
      ],
    });

    render(<PermissionBar permissions={[perm]} sessionId="sess_w3" onRespond={onRespond} />);

    fireEvent.click(screen.getByRole('button', { name: 'Allow Always' }));
    expect(onRespond).not.toHaveBeenCalled();
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Cancel' }));
    fireEvent.keyDown(screen.getByRole('button', { name: 'Confirm Allow All' }), { key: 'Enter' });
    expect(onRespond).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'Confirm Allow All' }));
    await waitFor(() => expect(onRespond).toHaveBeenCalledWith(perm, 'allow_always'));
  });
});

describe('TurnOutlineRail', () => {
  const sampleCheckpoint: CheckpointInfo = {
    turn_id: 't2',
    ref: 'refs/tern/checkpoints/s/t2',
    commit: 'abcdef1',
    base_commit: '1234567',
    files_changed: 2,
    additions: 12,
    deletions: 3,
    created_at: '2026-12-11T00:00:00Z',
  };

  const threeTurns: TurnOutlineItem[] = [
    { turnKey: 'k1', label: 'Inspect sidebar sort order', hasError: false },
    { turnKey: 'k2', label: 'Fix narrow split diff clipping', hasError: true, checkpoint: sampleCheckpoint },
    { turnKey: 'k3', label: 'Run Vitest verification', hasError: false },
  ];

  function OutlineHarness({ turns, width }: { turns: TurnOutlineItem[]; width: number }) {
    const scrollRef = useRef<HTMLDivElement>(null);
    return (
      <div>
        <TurnOutlineRail turns={turns} scrollContainerRef={scrollRef} viewportWidth={width} />
        <div ref={scrollRef}>
          {turns.map((t) => (
            <section key={t.turnKey} data-turn-section="" data-turn-key={t.turnKey}>
              {t.label}
            </section>
          ))}
        </div>
      </div>
    );
  }

  it('hides on fewer than 3 turns or narrow canvas widths and shows tooltip + jumps when visible', () => {
    const scrollIntoView = vi.fn();
    const origScrollIntoView = HTMLElement.prototype.scrollIntoView;
    HTMLElement.prototype.scrollIntoView = scrollIntoView;
    try {
      const { rerender } = render(<OutlineHarness turns={threeTurns.slice(0, 2)} width={900} />);
      expect(screen.queryByTestId('turn-outline-rail')).not.toBeInTheDocument();

      rerender(<OutlineHarness turns={threeTurns} width={560} />);
      expect(screen.queryByTestId('turn-outline-rail')).not.toBeInTheDocument();

      rerender(<OutlineHarness turns={threeTurns} width={820} />);
      expect(screen.getByTestId('turn-outline-rail')).toBeInTheDocument();

      const tick1 = screen.getByTestId('turn-outline-tick-1');
      fireEvent.mouseEnter(tick1);
      const tooltip = screen.getByTestId('turn-outline-tooltip');
      expect(tooltip).toHaveTextContent('#2 / 3');
      expect(tooltip).toHaveTextContent('异常');
      expect(tooltip).toHaveTextContent('+12');
      expect(tooltip).toHaveTextContent('-3');

      fireEvent.click(tick1);
      expect(scrollIntoView).toHaveBeenCalledWith({ block: 'start', behavior: 'smooth' });
      expect(tick1).toHaveAttribute('aria-current', 'true');
    } finally {
      HTMLElement.prototype.scrollIntoView = origScrollIntoView;
    }
  });
});

describe('ChatCanvas jump pill when PermissionBar is already visible', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    localStorage.clear();
  });

  it('suppresses redundant Jump to approval pill near bottom or when pinned PermissionBar is visible', () => {
    useAppStore.setState({
      demoMode: true,
      activeServerId: 'local',
      activeSessionId: 'sess_w3',
      sessionsByServer: {
        local: [
          {
            session_id: 'sess_w3',
            project_id: 'proj_1',
            cwd: '/repo',
            pool: 'standard',
            title: 'Compact thread',
            status: 'waiting_permission',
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
          },
        ],
      },
      chatItemsBySession: {
        'local::sess_w3': [
          {
            kind: 'user_message',
            id: 'u1',
            seq: 1,
            timestamp: '2026-12-11T00:00:00Z',
            turnId: 't1',
            text: 'Check status',
            attachments: [],
          },
        ],
      },
      pendingPermissions: [makePermission()],
      checkpointsBySession: {},
    });

    const { container } = render(<ChatCanvas />);
    const scroller = container.querySelector('.overflow-y-auto') as HTMLDivElement;
    const approvalEl = container.querySelector('[data-approval-stack]') as HTMLElement;
    vi.spyOn(approvalEl, 'getBoundingClientRect').mockReturnValue({
      top: 420,
      bottom: 580,
      left: 100,
      right: 700,
      width: 600,
      height: 160,
      x: 100,
      y: 420,
      toJSON: () => ({}),
    });

    Object.defineProperty(scroller, 'scrollHeight', { configurable: true, value: 1200 });
    Object.defineProperty(scroller, 'clientHeight', { configurable: true, value: 300 });
    // Near bottom (< 160px): no jump pill rendered
    Object.defineProperty(scroller, 'scrollTop', { configurable: true, writable: true, value: 805 });
    fireEvent.scroll(scroller);
    expect(screen.queryByTestId('jump-to-approval-pill')).not.toBeInTheDocument();
    expect(screen.queryByTestId('scroll-to-bottom-pill')).not.toBeInTheDocument();

    // Scrolled far up while pinned PermissionBar is visible inside window viewport: calm scroll-to-bottom pill
    scroller.scrollTop = 100;
    fireEvent.scroll(scroller);
    expect(screen.queryByTestId('jump-to-approval-pill')).not.toBeInTheDocument();
    expect(screen.getByTestId('scroll-to-bottom-pill')).toBeInTheDocument();
  });
});

describe('Composer snippets expansion, Alt+ArrowUp isolation, and bypass confirmation', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    localStorage.clear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  function seedComposerState() {
    const wtPath = 'C:\\Repo\\.worktrees\\feat-ui';
    const patchConfigSpy = vi.fn().mockResolvedValue(true);
    useAppStore.setState({
      demoMode: true,
      activeServerId: 'local',
      activeSessionId: 'sess_w3',
      projectsByServer: {
        local: [
          {
            id: 'proj_1',
            name: 'agy-mobile',
            path: 'c:/repo',
            git_branch: 'dev',
            dirty_count: 1,
            active_sessions: 1,
          },
        ],
      },
      sessionsByServer: {
        local: [
          {
            session_id: 'sess_w3',
            project_id: 'proj_1',
            cwd: wtPath,
            pool: 'standard',
            title: 'Composer W3',
            status: 'running',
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
      commandsBySession: {
        'local::sess_w3': [
          { name: 'btw', description: 'Side question' },
          { name: 'shadowed', description: 'Official ACP command' },
        ],
      },
      configBySession: {
        'local::sess_w3': {
          config_options: [],
          modes: [{ id: 'default', name: 'Default', description: 'Standard permission prompts' }],
          current_mode_id: 'default',
          auto_approve_all: false,
        },
      },
      gitBranchesByProject: {
        [gitBranchCacheKey('local', 'proj_1', wtPath)]: {
          current: 'tern/feat-ui',
          detached: false,
          branches: [{ name: 'tern/feat-ui', short_hash: 'abc1234', upstream: '', current: true }],
        },
      },
      localQueuedPromptsBySession: {
        'local::sess_w3': [
          {
            queue_id: 'lq_1',
            session_id: 'sess_w3',
            text: 'Follow-up verification prompt',
            attachments: [],
            created_at: '2026-12-11T00:00:00Z',
            position: 1,
            local: true,
          },
        ],
      },
      queuedPromptsBySession: { 'local::sess_w3': [] },
      patchActiveSessionConfig: patchConfigSpy,
    });
    return { patchConfigSpy, wtPath };
  }

  it('expands prompt snippets in / popover without overriding official ACP commands', () => {
    const { wtPath } = seedComposerState();
    savePromptSnippets([
      {
        id: 's_custom',
        trigger: 'audit-wt',
        title: '审计 worktree',
        body: 'Review {{project}} @ {{branch}} in {{cwd}}',
        updatedAt: 1,
      },
      {
        id: 's_shadow',
        trigger: 'shadowed',
        title: 'Should be hidden',
        body: 'Must not override official command',
        updatedAt: 2,
      },
    ]);

    render(<Composer />);
    const textarea = screen.getByRole('textbox') as HTMLTextAreaElement;

    fireEvent.change(textarea, { target: { value: '/', selectionStart: 1 } });
    expect(screen.getByTestId('slash-snippet-audit-wt')).toBeInTheDocument();
    expect(screen.queryByTestId('slash-snippet-shadowed')).not.toBeInTheDocument();

    fireEvent.mouseDown(screen.getByTestId('slash-snippet-audit-wt'));
    expect(textarea.value).toBe(`Review agy-mobile @ tern/feat-ui in ${wtPath}`);
  });

  it('calls native stopImmediatePropagation on Alt+ArrowUp queue recall and guards bypass mode', async () => {
    const { patchConfigSpy } = seedComposerState();
    const windowKeySpy = vi.fn();
    window.addEventListener('keydown', windowKeySpy);

    try {
      render(<Composer />);
      const textarea = screen.getByRole('textbox') as HTMLTextAreaElement;

      const nativeEvent = new KeyboardEvent('keydown', {
        key: 'ArrowUp',
        altKey: true,
        bubbles: true,
        cancelable: true,
      });
      const stopImmSpy = vi.spyOn(nativeEvent, 'stopImmediatePropagation');
      act(() => {
        textarea.dispatchEvent(nativeEvent);
      });
      expect(textarea.value).toBe('Follow-up verification prompt');
      expect(stopImmSpy).toHaveBeenCalled();

      // Mode popover bypass switch requires inline confirmation
      fireEvent.click(screen.getByTestId('execution-mode-trigger'));
      fireEvent.click(screen.getByRole('button', { name: /完全访问/ }));
      expect(patchConfigSpy).not.toHaveBeenCalled();
      expect(screen.getByTestId('composer-bypass-confirm')).toBeInTheDocument();
      expect(document.activeElement).toBe(screen.getByRole('button', { name: '取消' }));

      fireEvent.keyDown(screen.getByRole('button', { name: '确认开启' }), { key: 'Enter' });
      expect(patchConfigSpy).not.toHaveBeenCalled();

      fireEvent.click(screen.getByRole('button', { name: '确认开启' }));
      await waitFor(() =>
        expect(patchConfigSpy).toHaveBeenCalledWith({ mode: 'bypass', auto_approve_all: true })
      );
    } finally {
      window.removeEventListener('keydown', windowKeySpy);
    }
  });
});
