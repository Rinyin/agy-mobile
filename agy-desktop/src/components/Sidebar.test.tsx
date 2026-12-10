import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useAppStore } from '../state/useAppStore';
import type { ManagedServer, ProjectSummary, SessionSummary } from '../types/models';
import * as formatUtils from '../utils/format';
import { Sidebar } from './Sidebar';
import { Titlebar } from './Titlebar';
import { SettingsModal } from './modals/SettingsModal';

function makeServer(overrides: Partial<ManagedServer> = {}): ManagedServer {
  return {
    id: 'local',
    isLocal: true,
    name: 'This PC',
    baseUrl: 'http://127.0.0.1:18787',
    remoteUrl: 'http://100.64.18.42:8787',
    token: 'tok',
    bypassProxy: true,
    pairingUri: '',
    connectionState: 'connected',
    latencyMs: 3,
    platform: 'windows/amd64',
    info: {
      server_name: 'Workstation',
      bridge_version: '1.2.0',
      agy_version: '1.5.21',
      auth_status: 'authenticated',
      agy_ready: true,
      latest_seq: 10,
      active_task_count: 0,
      pending_permission_count: 0,
      warm_pool: {
        enabled: true,
        initial_idle: 1,
        min_idle: 1,
        max_overflow: 1,
        hard_cap: 4,
        ready_count: 2,
        warming_count: 0,
        hits: 9,
        inflight_hits: 1,
        misses: 2,
        evictions: 0,
        slots: [],
      },
    },
    proxyStatus: {
      mode: 'system',
      enabled: true,
      source: 'wininet',
      http_proxy: 'http://127.0.0.1:7897',
      https_proxy: 'http://127.0.0.1:7897',
      all_proxy: '',
      no_proxy: 'localhost',
      reload_pending: false,
    },
    lastAckedSeq: 10,
    error: null,
    ...overrides,
  };
}

function makeProject(overrides: Partial<ProjectSummary> = {}): ProjectSummary {
  return {
    id: 'proj_1',
    name: 'tern-core',
    path: 'C:\\Work\\tern-core',
    git_branch: 'dev',
    dirty_count: 1,
    active_sessions: 1,
    ...overrides,
  };
}

function makeSession(overrides: Partial<SessionSummary> & { session_id: string }): SessionSummary {
  return {
    project_id: 'proj_1',
    cwd: 'C:\\Work\\tern-core',
    pool: 'standard',
    title: overrides.session_id,
    status: 'idle',
    model: 'gemini-2.5-pro',
    thinking_level: 'medium',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: '2026-12-10T01:00:00Z',
    updated_at: '2026-12-10T01:00:00Z',
    ...overrides,
  };
}

describe('Wave 2 fe-sidebar: Sidebar, ConfirmDialog, Titlebar, GitBranchSwitcher, SettingsModal', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    window.localStorage.clear();
    useAppStore.setState({
      demoMode: true,
      sidebarCollapsed: false,
      activeServerId: 'local',
      activeSessionId: 'sess_idle',
      servers: [makeServer()],
      projectsByServer: { local: [makeProject()] },
      sessionsByServer: {
        local: [
          makeSession({
            session_id: 'sess_idle',
            title: 'Idle Recent Thread',
            updated_at: '2026-12-10T10:00:00Z',
          }),
          makeSession({
            session_id: 'sess_err',
            title: 'Failed Build Thread',
            status: 'error',
            worktree_path: 'C:\\Work\\tern-core\\.worktrees\\fix-build',
            updated_at: '2026-12-10T08:00:00Z',
          }),
          makeSession({
            session_id: 'sess_pinned',
            title: 'Pinned Architecture Spec',
            pinned: true,
            pinned_at: '2026-12-10T09:00:00Z',
            updated_at: '2026-12-10T07:00:00Z',
          }),
          makeSession({
            session_id: 'sess_archived',
            title: 'Old Archived Thread',
            archived: true,
            archived_at: '2026-12-09T09:00:00Z',
            updated_at: '2026-12-09T09:00:00Z',
          }),
        ],
      },
      chatItemsBySession: {},
      unreadBySession: {},
      pendingPermissions: [],
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders pinned section, collapsed archived drawer, git_branch pill, worktree badge, and activity sort toggle', () => {
    render(<Sidebar />);

    // Pinned thread appears in dedicated Pinned section
    const pinnedSec = screen.getByTestId('pinned-threads-section');
    expect(within(pinnedSec).getByText('Pinned Architecture Spec')).toBeInTheDocument();

    // Project git_branch pill and session worktree badge render (`wt:<slug>` format)
    expect(screen.getByTestId('project-branch-proj_1')).toHaveTextContent('dev');
    expect(screen.getByTestId('thread-worktree-sess_err')).toHaveTextContent('wt:fix-build');

    // Archived thread is hidden by default until toggle clicked
    expect(screen.queryByText('Old Archived Thread')).not.toBeInTheDocument();
    fireEvent.click(screen.getByTestId('archived-section-toggle'));
    expect(screen.getByText('Old Archived Thread')).toBeInTheDocument();

    // Toggle sort mode from Recent -> Activity puts Failed Build Thread ahead of Idle Recent Thread
    const projGroup = screen.getByTestId('project-group-proj_1');
    const beforeRows = within(projGroup).getAllByTestId(/^thread-row-/);
    expect(beforeRows[0]).toHaveAttribute('data-testid', 'thread-row-sess_idle');

    fireEvent.click(screen.getByTestId('sidebar-sort-toggle'));
    expect(screen.getByTestId('sidebar-sort-toggle')).toHaveTextContent('活跃');
    const afterRows = within(projGroup).getAllByTestId(/^thread-row-/);
    expect(afterRows[0]).toHaveAttribute('data-testid', 'thread-row-sess_err');
  });

  it('requires ConfirmDialog before deleting a thread and fetches history before exporting unvisited thread', async () => {
    const deleteSpy = vi.fn().mockResolvedValue(undefined);
    const exportFetchSpy = vi.fn().mockResolvedValue([
      {
        kind: 'user_message',
        id: 'u1',
        seq: 1,
        timestamp: '2026-12-10T08:00:00Z',
        turnId: 't1',
        text: 'Exported hello',
        attachments: [],
      },
    ]);
    const downloadSpy = vi.spyOn(formatUtils, 'downloadTextFile').mockImplementation(() => {});

    useAppStore.setState({
      deleteSession: deleteSpy,
      fetchSessionItemsForExport: exportFetchSpy,
    });

    render(<Sidebar />);

    // Open thread overflow menu for unvisited `sess_err`
    const errRow = screen.getByTestId('thread-row-sess_err');
    fireEvent.click(within(errRow).getByRole('button', { name: 'Thread actions' }));
    const menu = screen.getByTestId('thread-actions-menu');

    // Export Markdown triggers fetchSessionItemsForExport when chatItemsBySession is empty
    fireEvent.click(within(menu).getByText('导出 Markdown'));
    await waitFor(() => {
      expect(exportFetchSpy).toHaveBeenCalledWith('local', 'sess_err');
      expect(downloadSpy).toHaveBeenCalledWith(
        'Failed_Build_Thread.md',
        expect.stringContaining('Exported hello'),
        'text/markdown;charset=utf-8'
      );
    });

    // Re-open menu and click Delete -> opens ConfirmDialog, does NOT delete immediately
    fireEvent.click(within(errRow).getByRole('button', { name: 'Thread actions' }));
    fireEvent.click(within(screen.getByTestId('thread-actions-menu')).getByText('删除对话'));
    const dialog = screen.getByRole('alertdialog');
    expect(dialog).toBeInTheDocument();
    expect(deleteSpy).not.toHaveBeenCalled();

    // Esc cancels without deleting
    fireEvent.keyDown(window, { key: 'Escape' });
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument();
    expect(deleteSpy).not.toHaveBeenCalled();

    // Re-open Delete and click confirm -> calls deleteSession
    fireEvent.click(within(errRow).getByRole('button', { name: 'Thread actions' }));
    fireEvent.click(within(screen.getByTestId('thread-actions-menu')).getByText('删除对话'));
    fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: '确认删除' }));
    await waitFor(() => {
      expect(deleteSpy).toHaveBeenCalledWith('local', 'sess_err');
    });
  });

  it('supports SettingsModal env proxy mode, warm_pool card, shortcuts link, and Auto-Approve confirmation', async () => {
    const updateProxySpy = vi.fn().mockResolvedValue(undefined);
    const setGlobalSpy = vi.fn().mockResolvedValue(undefined);
    const setModalSpy = vi.fn();

    useAppStore.setState({
      updateProxyConfig: updateProxySpy,
      setGlobalAutoApproveAll: setGlobalSpy,
      setActiveModal: setModalSpy,
    });

    render(<SettingsModal />);

    // Select 'env' proxy mode and apply
    fireEvent.click(screen.getByTestId('proxy-mode-env'));
    fireEvent.click(screen.getByRole('button', { name: '应用代理设置' }));
    await waitFor(() => {
      expect(updateProxySpy).toHaveBeenCalledWith(
        expect.objectContaining({ mode: 'env', apply_now: true })
      );
    });

    // Warm pool telemetry card renders
    expect(screen.getByTestId('settings-warm-pool-card')).toHaveTextContent('就绪 2');

    // Enabling Auto-Approve opens confirmation dialog instead of toggling immediately
    fireEvent.click(screen.getByRole('switch', { name: 'Auto-Approve All Permissions' }));
    expect(setGlobalSpy).not.toHaveBeenCalled();
    const confirm = screen.getByRole('alertdialog');
    fireEvent.click(within(confirm).getByRole('button', { name: '开启全局免审批' }));
    await waitFor(() => {
      expect(setGlobalSpy).toHaveBeenCalledWith(true);
    });

    // Shortcuts button opens 'shortcuts' modal
    fireEvent.click(screen.getByRole('button', { name: /查看全部快捷键/ }));
    expect(setModalSpy).toHaveBeenCalledWith('shortcuts');

    // Sound cues toggle & Prompt Snippets CRUD (including reserved /logout guard)
    const soundSwitch = screen.getByRole('switch', { name: 'Background Sound Cues' });
    expect(soundSwitch).toBeInTheDocument();
    fireEvent.click(soundSwitch);
    expect(useAppStore.getState().soundCueEnabled).toBe(true);

    expect(screen.getByTestId('settings-snippets-section')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /新建片段/ }));
    fireEvent.change(screen.getByLabelText('Snippet trigger'), { target: { value: 'logout' } });
    fireEvent.change(screen.getByLabelText('Snippet title'), { target: { value: 'Blocked' } });
    fireEvent.change(screen.getByLabelText('Snippet body'), { target: { value: 'Nope' } });
    fireEvent.click(screen.getByRole('button', { name: '保存片段' }));
    expect(screen.getByText(/保留命令 \/logout/)).toBeInTheDocument();

    fireEvent.change(screen.getByLabelText('Snippet trigger'), { target: { value: 'ship-check' } });
    fireEvent.change(screen.getByLabelText('Snippet title'), { target: { value: '发布检查' } });
    fireEvent.change(screen.getByLabelText('Snippet body'), { target: { value: 'Check {{branch}}' } });
    fireEvent.click(screen.getByRole('button', { name: '保存片段' }));
    expect(screen.getByTestId('snippet-row-ship-check')).toBeInTheDocument();
  });

  it('renders Titlebar warm_pool pill and GitBranchSwitcher with graceful unsupported degradation', async () => {
    const loadBranchesSpy = vi.fn().mockResolvedValue({
      current: 'dev',
      detached: false,
      branches: [
        { name: 'dev', short_hash: 'a268d29', upstream: 'origin/dev', current: true },
        { name: 'main', short_hash: 'fb67f77', upstream: 'origin/main', current: false },
      ],
    });
    const checkoutSpy = vi.fn().mockResolvedValue(true);

    useAppStore.setState({
      loadGitBranches: loadBranchesSpy,
      gitCheckout: checkoutSpy,
      gitBranchesByProject: {
        'local::proj_1': {
          current: 'dev',
          detached: false,
          branches: [
            { name: 'dev', short_hash: 'a268d29', upstream: 'origin/dev', current: true },
            { name: 'main', short_hash: 'fb67f77', upstream: 'origin/main', current: false },
          ],
        },
      },
    });

    render(<Titlebar />);
    expect(screen.getByTestId('warm-pool-pill')).toHaveTextContent('2');

    fireEvent.click(screen.getByTestId('git-branch-switcher-trigger'));
    await waitFor(() => {
      expect(loadBranchesSpy).toHaveBeenCalledWith('proj_1', undefined);
    });
    const popover = screen.getByTestId('git-branch-switcher-popover');
    fireEvent.click(within(popover).getByText('main'));
    await waitFor(() => {
      expect(checkoutSpy).toHaveBeenCalledWith({ branch: 'main', create: false }, 'proj_1');
    });

    // Graceful degradation on older bridge returning unsupported: true
    act(() => {
      useAppStore.setState({
        unsupportedCapabilitiesByServer: { local: { gitBranches: true } },
      });
    });
    expect(screen.getByTestId('git-branch-static')).toHaveTextContent('dev');
  });

  it('filters to Needs Attention sessions, shows empty reset state, and overlays Alt+1..9 jump badges', () => {
    const reportedIds = vi.fn();
    const { rerender } = render(
      <Sidebar showAltJumpBadges={false} onVisibleJumpIdsChange={reportedIds} />
    );

    // Initially 1 session needs attention (`sess_err`)
    const filterBar = screen.getByTestId('sidebar-attention-filter');
    const attentionBtn = within(filterBar).getByRole('button', { name: /待关注/ });
    expect(attentionBtn).toHaveTextContent('1');

    // Click 待关注 -> only `sess_err` visible; idle & pinned idle hidden
    fireEvent.click(attentionBtn);
    expect(screen.getByTestId('thread-row-sess_err')).toBeInTheDocument();
    expect(screen.queryByTestId('thread-row-sess_idle')).not.toBeInTheDocument();
    expect(screen.queryByTestId('thread-row-sess_pinned')).not.toBeInTheDocument();

    // Clear all attention states -> renders crisp empty state with 1-click reset
    act(() => {
      const cur = useAppStore.getState().sessionsByServer.local ?? [];
      useAppStore.setState({
        sessionsByServer: {
          local: cur.map((s) => ({ ...s, status: 'idle' })),
        },
      });
    });
    const emptyState = screen.getByTestId('attention-empty-state');
    expect(emptyState).toHaveTextContent('当前没有待处理会话');
    fireEvent.click(within(emptyState).getByRole('button', { name: '显示全部会话' }));
    expect(screen.getByTestId('thread-row-sess_idle')).toBeInTheDocument();

    // Enable showAltJumpBadges -> displays hairline 1..3 badges matching reported order
    rerender(<Sidebar showAltJumpBadges={true} onVisibleJumpIdsChange={reportedIds} />);
    expect(screen.getByTestId('alt-jump-badge-1')).toHaveTextContent('1');
    expect(screen.getByTestId('alt-jump-badge-2')).toHaveTextContent('2');
    expect(screen.getByTestId('alt-jump-badge-3')).toHaveTextContent('3');
    const lastIds = reportedIds.mock.calls[reportedIds.mock.calls.length - 1][0] as string[];
    expect(lastIds).toEqual(['sess_pinned', 'sess_idle', 'sess_err']);
  });
});
