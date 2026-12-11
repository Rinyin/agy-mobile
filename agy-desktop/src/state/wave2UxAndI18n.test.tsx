import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { BridgeApiError, bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import { Composer } from '../components/Composer';
import { FilesGitInspector } from '../components/FilesGitInspector';
import { Sidebar } from '../components/Sidebar';
import { AttachmentPreviewModal } from '../components/modals/AttachmentPreviewModal';
import { CommandPalette } from '../components/modals/CommandPalette';
import { ConfirmDialog } from '../components/modals/ConfirmDialog';
import { EcosystemModal, ModalShell } from '../components/modals/EcosystemModal';
import { QuotaModal } from '../components/modals/QuotaModal';
import { SettingsModal } from '../components/modals/SettingsModal';
import {
  downloadSessionExport,
  exportSessionWithFallback,
  sanitizeExportFilename,
} from '../lib/sessionExport';
import type {
  DiagnosticsSnapshot,
  ManagedServer,
  SessionSummary,
} from '../types/models';
import * as formatUtils from '../utils/format';
import { resetReadCursorTracking, sessionKey, useAppStore } from './useAppStore';

function makeServer(overrides: Partial<ManagedServer> = {}): ManagedServer {
  return {
    id: 'local',
    isLocal: true,
    name: '此电脑（本地）',
    baseUrl: 'http://127.0.0.1:18787',
    remoteUrl: 'http://100.64.18.42:8787',
    token: 'tok_local_test',
    bypassProxy: true,
    pairingUri: '',
    connectionState: 'connected',
    latencyMs: 5,
    platform: 'windows/amd64',
    info: {
      bridge_version: '0.8.0',
      agy_version: '1.5.21',
      auth_status: 'authenticated',
      db_epoch: 'epoch-abcdef123456',
      server_name: 'Workstation',
      agy_ready: true,
      latest_seq: 42,
      active_task_count: 0,
      pending_permission_count: 0,
      warm_pool: {
        enabled: true,
        initial_idle: 1,
        min_idle: 1,
        max_overflow: 2,
        hard_cap: 4,
        ready_count: 1,
        warming_count: 0,
        hits: 3,
        inflight_hits: 0,
        misses: 1,
        evictions: 0,
        slots: [],
      },
    },
    proxyStatus: null,
    lastAckedSeq: 0,
    error: null,
    ...overrides,
  };
}

function makeSession(overrides: Partial<SessionSummary> = {}): SessionSummary {
  return {
    session_id: 'sess_1',
    project_id: 'proj_1',
    cwd: 'C:\\Work\\repo',
    pool: 'standard',
    title: '代理调试对话',
    status: 'idle',
    model: 'claude-sonnet-4-5',
    thinking_level: 'high',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: '2026-12-11T08:00:00Z',
    updated_at: '2026-12-11T09:00:00Z',
    ...overrides,
  };
}

const SAMPLE_DIAGNOSTICS: DiagnosticsSnapshot = {
  bridge_version: '0.8.0-dev',
  db_epoch: '9a8b7c6d5e4f3210',
  uptime_sec: 3725,
  go_version: 'go1.23.4',
  os: 'windows',
  arch: 'amd64',
  agy_ready: true,
  warm_pool: {
    ready_count: 2,
    warming_count: 1,
    hits: 9,
    inflight_hits: 1,
    misses: 2,
    evictions: 0,
    invalidation_reason: '',
  },
  proxy: {
    mode: 'system',
    enabled: true,
    http_proxy: 'http://127.0.0.1:7890',
    https_proxy: 'http://127.0.0.1:7890',
    all_proxy: '',
    no_proxy: 'localhost,127.0.0.1',
    source: 'wininet',
    manual_url: '',
    manual_has_credentials: false,
    reload_pending: false,
    active_turns: 0,
  },
  sqlite: {
    db_bytes: 2_097_152,
    wal_bytes: 65_536,
    session_count: 14,
    event_count: 420,
    pending_permissions: 1,
  },
  ws_clients: 2,
};

describe('Wave 2 Desktop UX, Chinese Unification & Sync Features', () => {
  const savedActions = (() => {
    const s = useAppStore.getState();
    return {
      refreshEcosystem: s.refreshEcosystem,
      refreshQuota: s.refreshQuota,
      selectSession: s.selectSession,
      markSessionRead: s.markSessionRead,
      markAllSessionsRead: s.markAllSessionsRead,
    };
  })();

  beforeEach(() => {
    resetReadCursorTracking();
    useAppStore.getState().dispose();
    useAppStore.setState(savedActions);
    window.localStorage.clear();
  });

  afterEach(() => {
    resetReadCursorTracking();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('(a) matches Chinese CommandPalette commands via English keywords (diagnostics, settings, export)', () => {
    const sess = makeSession({ session_id: 'sess_cmd', title: '架构讨论' });
    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      activeSessionId: 'sess_cmd',
      activeModal: 'command-palette',
      servers: [makeServer()],
      sessionsByServer: { local: [sess] },
      projectsByServer: { local: [] },
    });

    render(<CommandPalette />);
    const dialog = screen.getByRole('dialog', { name: '命令面板' });
    const searchInput = within(dialog).getByLabelText('命令面板搜索');

    // English keyword "diagnostics" matches Chinese "复制系统诊断"
    fireEvent.change(searchInput, { target: { value: '>diagnostics' } });
    expect(within(dialog).getByRole('option', { name: /复制系统诊断/ })).toBeInTheDocument();

    // English keyword "settings" matches Chinese "打开设置与代理"
    fireEvent.change(searchInput, { target: { value: '>settings' } });
    expect(within(dialog).getByRole('option', { name: /打开设置与代理/ })).toBeInTheDocument();

    // English keyword "export" matches both Chinese Markdown and JSON export commands
    fireEvent.change(searchInput, { target: { value: '>export' } });
    expect(within(dialog).getByRole('option', { name: /导出 Markdown \(\.md\)/ })).toBeInTheDocument();
    expect(within(dialog).getByRole('option', { name: /导出 JSON \(\.json\)/ })).toBeInTheDocument();
  });

  it('(b) renders redacted diagnostics card in SettingsModal, copies JSON, and degrades cleanly on HTTP 404', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    });

    const diagSpy = vi
      .spyOn(bridgeClient, 'getDiagnostics')
      .mockResolvedValueOnce(SAMPLE_DIAGNOSTICS);

    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      servers: [makeServer()],
      projectsByServer: { local: [] },
      sessionsByServer: { local: [] },
    });

    const { unmount } = render(<SettingsModal />);
    const card = screen.getByTestId('settings-diagnostics-card');

    await waitFor(() => {
      expect(diagSpy).toHaveBeenCalledTimes(1);
      expect(card).toHaveTextContent('0.8.0-dev');
      expect(card).toHaveTextContent('agy 就绪');
      expect(card).toHaveTextContent('1时 2分');
      expect(card).toHaveTextContent('9a8b7c6d');
      expect(card).toHaveTextContent('14 / 420 / 1');
      expect(card).toHaveTextContent('已自动脱敏，不含令牌、代理密码或凭据信息');
    });

    // Click copy JSON -> writes formatted diagnostics snapshot to clipboard
    fireEvent.click(within(card).getByRole('button', { name: '复制诊断信息' }));
    await waitFor(() => {
      expect(writeText).toHaveBeenCalledTimes(1);
      expect(writeText.mock.calls[0][0]).toContain('"bridge_version": "0.8.0-dev"');
      expect(writeText.mock.calls[0][0]).not.toContain('tok_local_test');
      expect(within(card).getByText('已复制')).toBeInTheDocument();
    });

    unmount();

    // Older v0.7.x bridge returning 404 renders friendly unsupported notice without throwing
    diagSpy.mockRejectedValueOnce(new BridgeApiError(404, 'NOT_FOUND', 'not found'));
    render(<SettingsModal />);
    const card404 = screen.getByTestId('settings-diagnostics-card');
    await waitFor(() => {
      expect(card404).toHaveTextContent('暂不支持');
      expect(card404).toHaveTextContent('/api/v1/diagnostics');
    });
    expect(within(card404).getByRole('button', { name: '复制诊断信息' })).toBeDisabled();
  });

  it('(c) syncs markSessionRead on opening unread session, clears unread dot on WS session.read, and supports mark-all-read', async () => {
    vi.useFakeTimers();

    let wsFrameHandler: ((payload: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      wsFrameHandler = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onBridgeWsState').mockImplementation(async () => () => {});
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockImplementation(async () => () => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockImplementation(async () => () => {});
    vi.spyOn(tauri, 'bridgeWsConnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'updateTrayBadge').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
      status: 'running',
      local_url: 'http://127.0.0.1:18787',
      remote_url: 'http://100.64.18.42:8787',
      token: 'tok_local_test',
      server_name: 'Workstation',
      pairing_uri: '',
    });
    vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
    vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue({
      enabled: false,
      server: '',
      override_list: '',
      auto_config_url: '',
      resolved_http: '',
      resolved_https: '',
      resolved_no_proxy: '',
      source: 'direct',
    });

    const s1 = makeSession({
      session_id: 'sess_unread_1',
      title: '未读任务一',
      latest_seq: 42,
      last_read_seq: 10,
      has_unread: true,
      attention_state: 'unread_done',
    });
    const s2 = makeSession({
      session_id: 'sess_unread_2',
      title: '手机端将读的任务',
      latest_seq: 100,
      last_read_seq: 40,
      has_unread: true,
      attention_state: 'unread_done',
    });

    const markReadSpy = vi.spyOn(bridgeClient, 'markSessionRead').mockResolvedValue({
      session_id: 'sess_unread_1',
      last_read_seq: 42,
      latest_seq: 42,
      has_unread: false,
      pending_permission_count: 0,
      attention_state: 'idle',
    });
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: makeServer().info!,
      latencyMs: 3,
    });
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([
      { id: 'proj_1', name: 'agy-mobile', path: 'C:\\Work\\repo', git_branch: 'dev', dirty_count: 0, active_sessions: 2 },
    ]);
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([s1, s2]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(SAMPLE_DIAGNOSTICS.proxy!);
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: s1,
      session_id: 'sess_unread_1',
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({
      events: [],
      latest_seq: 42,
    });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({
      activity: null,
      queued_prompts: [],
    });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
      root_session_id: 'sess_unread_1',
      current_session_id: 'sess_unread_1',
      branches: [s1],
    });
    vi.spyOn(bridgeClient, 'listCheckpoints').mockResolvedValue({
      session_id: 'sess_unread_1',
      checkpoints: [],
    });

    await act(async () => {
      await useAppStore.getState().initialize();
    });
    // Reset selection to draft so s1 and s2 both start unread cleanly before clicking s1
    act(() => {
      useAppStore.setState({
        activeSessionId: null,
        sessionsByServer: { local: [s1, s2] },
      });
    });
    resetReadCursorTracking();
    markReadSpy.mockClear();

    render(<Sidebar />);

    // Both unread sessions surface under Sidebar + subtle "全部标为已读" button appears
    expect(screen.getByTestId('mark-all-read-btn')).toBeInTheDocument();

    // Selecting unread s1 optimistically clears its unread state and calls debounced markSessionRead
    await act(async () => {
      await useAppStore.getState().selectSession('local', 'sess_unread_1');
    });
    expect(markReadSpy).not.toHaveBeenCalled();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(450);
    });
    expect(markReadSpy).toHaveBeenCalledTimes(1);
    expect(markReadSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'local' }),
      'sess_unread_1',
      42
    );

    // Calling markSessionRead again for same seq deduplicates (no second HTTP call)
    act(() => {
      useAppStore.getState().markSessionRead('local', 'sess_unread_1', { seq: 42 });
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(450);
    });
    expect(markReadSpy).toHaveBeenCalledTimes(1);

    // Cross-device `session.read` WS frame from Android immediately clears s2's unread indicator
    expect(wsFrameHandler).toBeDefined();

    useAppStore.setState({ unreadBySession: { 'local::sess_unread_2': true } });
    wsFrameHandler?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 0,
        ts: '2026-12-11T09:04:00Z',
        session_id: 'sess_unread_2',
        type: 'session.read_updated',
        payload: {
          session_id: 'sess_unread_2',
          last_read_seq: 90,
          latest_seq: 90,
          has_unread: false,
          attention_state: 'idle',
        },
      }),
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(120);
    });
    expect(useAppStore.getState().sessionsByServer.local?.find((s) => s.session_id === s2.session_id))
      .toMatchObject({ latest_seq: 100, last_read_seq: 90, has_unread: true, attention_state: 'unread_done' });
    expect(useAppStore.getState().unreadBySession['local::sess_unread_2']).toBe(true);

    act(() => {
      wsFrameHandler?.({
        server_id: 'local',
        data: JSON.stringify({
          seq: 99,
          ts: '2026-12-11T09:05:00Z',
          session_id: 'sess_unread_2',
          type: 'session.read',
          payload: {
            session_id: 'sess_unread_2',
            last_read_seq: 100,
            latest_seq: 100,
            has_unread: false,
            attention_state: 'idle',
          },
        }),
      });
    });

    // Flush streamBatcher timer
    await act(async () => {
      await vi.advanceTimersByTimeAsync(120);
    });

    const updatedS2 = (useAppStore.getState().sessionsByServer.local ?? []).find(
      (s) => s.session_id === 'sess_unread_2'
    );
    expect(updatedS2?.has_unread).toBe(false);
    expect(updatedS2?.last_read_seq).toBe(100);
    expect(updatedS2?.attention_state).toBe('idle');
    expect(screen.queryByTestId('mark-all-read-btn')).not.toBeInTheDocument();

    // Older bridge returning 404 silently stops further read-sync calls without error toasts
    markReadSpy.mockRejectedValueOnce(new BridgeApiError(404, 'NOT_FOUND', 'unsupported'));
    const toastsBefore = useAppStore.getState().toasts.length;
    act(() => {
      useAppStore.getState().markSessionRead('local', 'sess_unread_2', { seq: 130, immediate: true });
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(50);
    });
    expect(useAppStore.getState().toasts.length).toBe(toastsBefore);

    // Subsequent call on same server is skipped after 404 detection
    const callsAfter404 = markReadSpy.mock.calls.length;
    act(() => {
      useAppStore.getState().markSessionRead('local', 'sess_unread_2', { seq: 131, immediate: true });
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(50);
    });
    expect(markReadSpy.mock.calls.length).toBe(callsAfter404);
  });

  it('(d) exports canonical server Markdown/JSON via exportSession and falls back cleanly on HTTP 404', async () => {
    const server = makeServer();
    const sess = makeSession({ session_id: 'sess_exp_1', title: '诊断与同步:方案/设计' });
    const exportSpy = vi.spyOn(bridgeClient, 'exportSession');
    const downloadSpy = vi.spyOn(formatUtils, 'downloadTextFile').mockImplementation(() => {});
    const pushToast = vi.fn();

    // Preserves CJK characters and strips unsafe filename characters
    expect(sanitizeExportFilename(sess.title, sess.session_id, 'md')).toBe('诊断与同步_方案_设计.md');

    // 1. Canonical server Markdown export succeeds
    exportSpy.mockResolvedValueOnce({
      content: '# Full Canonical History\n\nAll turns from SQLite.',
      contentType: 'text/markdown; charset=utf-8',
      format: 'markdown',
    });
    const okMd = await downloadSessionExport({
      server,
      demoMode: false,
      session: sess,
      localItems: [],
      format: 'markdown',
      pushToast,
    });
    expect(okMd).toBe(true);
    expect(exportSpy).toHaveBeenCalledWith(
      { id: server.id, baseUrl: server.baseUrl, token: server.token, bypassProxy: server.bypassProxy },
      'sess_exp_1',
      'markdown'
    );
    expect(downloadSpy).toHaveBeenCalledWith(
      '诊断与同步_方案_设计.md',
      '# Full Canonical History\n\nAll turns from SQLite.',
      'text/markdown; charset=utf-8'
    );
    expect(pushToast).toHaveBeenLastCalledWith(
      expect.objectContaining({ kind: 'success', title: '已导出 Markdown' })
    );

    // 2. Canonical server JSON export falls back cleanly to local history on HTTP 404
    exportSpy.mockRejectedValueOnce(new BridgeApiError(404, 'NOT_FOUND', 'export unsupported'));
    const loadLocalItems = vi.fn().mockResolvedValue([
      {
        kind: 'user_message' as const,
        id: 'u1',
        seq: 1,
        timestamp: '2026-12-11T08:00:00Z',
        turnId: 't1',
        text: 'Local fallback message',
        attachments: [],
      },
    ]);

    const fallbackResult = await exportSessionWithFallback({
      server,
      demoMode: false,
      session: sess,
      localItems: [],
      loadLocalItems,
      format: 'json',
    });
    expect(fallbackResult.source).toBe('local');
    expect(fallbackResult.filename).toBe('诊断与同步_方案_设计.json');
    expect(loadLocalItems).toHaveBeenCalledTimes(1);
    const parsed = JSON.parse(fallbackResult.content) as {
      session: SessionSummary;
      items: Array<{ text?: string }>;
    };
    expect(parsed.session.session_id).toBe('sess_exp_1');
    expect(parsed.items[0].text).toBe('Local fallback message');
  });

  it('(e) renders Chinese empty states in EcosystemModal (MCP/Plugins/Agents) and Chinese copy in AttachmentPreviewModal & QuotaModal', () => {
    const refreshEco = vi.fn().mockResolvedValue(undefined);
    const refreshQuota = vi.fn().mockResolvedValue(undefined);
    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      servers: [makeServer()],
      mcpServers: [],
      plugins: [],
      agents: [],
      ecosystemLoading: false,
      refreshEcosystem: refreshEco,
      refreshQuota,
      previewAttachment: {
        filename: 'screenshot.png',
        mimeType: 'image/png',
        url: 'blob:demo-preview',
        size: 2048,
      },
      quota: {
        available: true,
        unavailable_reason: '',
        tier: { name: 'Antigravity Pro', id: 'pro', upgrade_uri: '' },
        description: '',
        credits: { available: true, remaining_credits: 1200 },
        fetched_at: '2026-12-11T09:00:00Z',
        groups: [
          {
            name: 'Claude 4.5',
            description: 'High reasoning tier',
            buckets: [
              {
                id: 'b1',
                name: '5h Window',
                description: 'Rolling 5-hour quota',
                window: '5h',
                remaining_percent: 82,
                remaining_fraction: 0.82,
                reset_time: new Date(Date.now() + 90 * 60_000).toISOString(),
              },
            ],
          },
        ],
      },
      quotaLoading: false,
    });

    // 1. EcosystemModal empty states across all 3 tabs
    const { unmount: unmountEco } = render(<EcosystemModal />);
    expect(screen.getByText('MCP 与扩展')).toBeInTheDocument();
    expect(screen.getByText(/暂未配置 MCP 服务/)).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /插件 \(0\)/ }));
    expect(screen.getByText('暂未安装任何插件。')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: /代理 \(0\)/ }));
    expect(screen.getByText('暂未发现已配置的代理。')).toBeInTheDocument();
    unmountEco();

    // 2. AttachmentPreviewModal Chinese controls
    const { unmount: unmountAtt } = render(<AttachmentPreviewModal />);
    const imgDialog = screen.getByRole('dialog', { name: 'screenshot.png' });
    expect(within(imgDialog).getByRole('button', { name: '缩小' })).toBeInTheDocument();
    expect(within(imgDialog).getByRole('button', { name: '放大' })).toBeInTheDocument();
    expect(within(imgDialog).getByRole('button', { name: '下载图片' })).toBeInTheDocument();
    expect(within(imgDialog).getByRole('button', { name: '关闭预览' })).toBeInTheDocument();
    unmountAtt();

    // 3. QuotaModal Chinese chrome while keeping ACP/bridge tier & group labels verbatim
    render(<QuotaModal />);
    expect(screen.getByText('配额与 AI Credits')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '强制刷新' })).toBeInTheDocument();
    expect(screen.getByText('订阅方案')).toBeInTheDocument();
    expect(screen.getByText('AI Credits 余额')).toBeInTheDocument();
    expect(screen.getByText('Antigravity Pro')).toBeInTheDocument();
    expect(screen.getByText('Claude 4.5')).toBeInTheDocument();
    expect(screen.getByText('82% 剩余')).toBeInTheDocument();
  });

  it('(f) traps Tab / Shift+Tab focus inside ModalShell and restores trigger focus on unmount', () => {
    const trigger = document.createElement('button');
    trigger.textContent = '触发按钮';
    document.body.appendChild(trigger);
    trigger.focus();
    expect(document.activeElement).toBe(trigger);

    const onClose = vi.fn();
    const { unmount } = render(
      <ModalShell title="焦点陷阱测试" onClose={onClose}>
        <button type="button">操作一</button>
        <button type="button">操作二</button>
      </ModalShell>
    );

    const closeBtn = screen.getByRole('button', { name: '关闭弹窗' });
    const btn1 = screen.getByRole('button', { name: '操作一' });
    const btn2 = screen.getByRole('button', { name: '操作二' });

    // Initial focus moves inside modal
    expect([closeBtn, btn1, btn2]).toContain(document.activeElement);

    // Tab on last focusable element wraps back to first focusable (close button)
    btn2.focus();
    fireEvent.keyDown(document, { key: 'Tab', shiftKey: false });
    expect(document.activeElement).toBe(closeBtn);

    // Shift+Tab on first focusable element wraps to last focusable (btn2)
    closeBtn.focus();
    fireEvent.keyDown(document, { key: 'Tab', shiftKey: true });
    expect(document.activeElement).toBe(btn2);

    // Unmounting restores focus back to the original trigger button
    unmount();
    expect(document.activeElement).toBe(trigger);
    trigger.remove();
  });

  it('(f2) nested focus traps keep Tab cycling inside the topmost dialog without parent ModalShell stealing focus', () => {
    const onParentClose = vi.fn();
    const onCancel = vi.fn();
    const onConfirm = vi.fn();

    const { rerender, unmount } = render(
      <>
        <ModalShell title="父级弹窗" onClose={onParentClose}>
          <button type="button">父操作一</button>
          <button type="button">父操作二</button>
        </ModalShell>
        <ConfirmDialog
          open={true}
          title="二次确认"
          description="确认继续吗？"
          confirmLabel="确认执行"
          cancelLabel="取消"
          onCancel={onCancel}
          onConfirm={onConfirm}
        />
      </>
    );

    const parentBtn2 = screen.getByRole('button', { name: '父操作二' });
    const confirmDialog = screen.getByRole('alertdialog');
    const confirmCancel = within(confirmDialog).getByRole('button', { name: '取消' });
    const confirmOk = within(confirmDialog).getByRole('button', { name: '确认执行' });

    // Tab from the last button in nested ConfirmDialog wraps inside ConfirmDialog (not parent ModalShell)
    confirmOk.focus();
    fireEvent.keyDown(document, { key: 'Tab', shiftKey: false });
    expect(confirmDialog.contains(document.activeElement)).toBe(true);
    expect(document.activeElement).not.toBe(parentBtn2);

    // Shift+Tab from first button inside ConfirmDialog wraps to confirmOk inside ConfirmDialog
    const nestedButtons = within(confirmDialog).getAllByRole('button');
    nestedButtons[0].focus();
    fireEvent.keyDown(document, { key: 'Tab', shiftKey: true });
    expect(document.activeElement).toBe(confirmOk);

    // Once nested ConfirmDialog closes, parent ModalShell resumes trapping Tab cleanly
    rerender(
      <>
        <ModalShell title="父级弹窗" onClose={onParentClose}>
          <button type="button">父操作一</button>
          <button type="button">父操作二</button>
        </ModalShell>
        <ConfirmDialog
          open={false}
          title="二次确认"
          confirmLabel="确认执行"
          cancelLabel="取消"
          onCancel={onCancel}
          onConfirm={onConfirm}
        />
      </>
    );

    expect(confirmCancel).not.toBeInTheDocument();
    const parentClose = screen.getByRole('button', { name: '关闭弹窗' });
    parentBtn2.focus();
    fireEvent.keyDown(document, { key: 'Tab', shiftKey: false });
    expect(document.activeElement).toBe(parentClose);

    unmount();
  });

  it.each([{ isComposing: true }, { keyCode: 229 }])(
    'keeps modal focus unchanged during IME Tab composition (%j)',
    (composition) => {
      render(
        <ModalShell title="输入法焦点" onClose={vi.fn()}>
          <button type="button">最后操作</button>
        </ModalShell>
      );
      const first = screen.getByRole('button', { name: '关闭弹窗' });
      const last = screen.getByRole('button', { name: '最后操作' });
      first.focus();
      fireEvent.keyDown(first, { key: 'Tab', shiftKey: true, ...composition });
      expect(document.activeElement).toBe(first);
      last.focus();
      fireEvent.keyDown(last, { key: 'Tab', ...composition });
      expect(document.activeElement).toBe(last);
      fireEvent.keyDown(last, { key: 'Tab' });
      expect(document.activeElement).toBe(first);
      fireEvent.keyDown(first, { key: 'Tab', shiftKey: true });
      expect(document.activeElement).toBe(last);
    }
  );

  it.each([
    ['default', 'Upstream Default'],
    ['plan', 'Inspect Without Changes'],
    ['edit', 'Upstream Editing'],
    ['custom_mode', 'Custom ACP Mode'],
    ['empty_name', ''],
  ])('renders ACP mode %s name verbatim in the active label and menu', (id, name) => {
    const sess = makeSession({ session_id: 'sess_mode', mode: id });
    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      activeSessionId: sess.session_id,
      servers: [makeServer()],
      sessionsByServer: { local: [sess] },
      configBySession: {
        [sessionKey('local', sess.session_id)]: {
          config_options: [],
          modes: [{ id, name, description: '' }],
          current_mode_id: id,
        },
      },
    });
    render(<Composer />);
    const trigger = screen.getByTestId('execution-mode-trigger');
    expect(trigger).toHaveTextContent(name || id);
    fireEvent.click(trigger);
    expect(within(screen.getByTestId('execution-mode-popover')).getByRole('button', { name: name || id }))
      .toBeInTheDocument();
  });

  it('(g) preserves dynamic ACP thinking intensity labels strictly verbatim in Composer', () => {
    const sess = makeSession({
      session_id: 'sess_acp',
      model: 'claude-sonnet-4-5',
      thinking_level: 'extra_high',
    });
    const key = sessionKey('local', 'sess_acp');
    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      activeSessionId: 'sess_acp',
      servers: [makeServer()],
      sessionsByServer: { local: [sess] },
      configBySession: {
        [key]: {
          config_options: [
            {
              id: 'model',
              name: 'Model',
              category: 'model',
              current_value: 'claude-sonnet-4-5',
              options: [{ value: 'claude-sonnet-4-5', label: 'Claude Sonnet 4.5', description: '' }],
            },
            {
              id: 'thinking',
              name: 'Thinking Effort',
              category: 'thought_level',
              current_value: 'extra_high',
              options: [
                { value: 'low', label: 'Low', description: '' },
                { value: 'medium', label: 'Medium', description: '' },
                { value: 'high', label: 'High', description: '' },
                { value: 'extra_high', label: 'Extra High', description: '' },
                { value: 'ultra', label: 'Ultra', description: '' },
              ],
            },
          ],
          modes: [{ id: 'default', name: 'Default', description: '' }],
          current_mode_id: 'default',
        },
      },
    });

    render(<Composer />);
    const trigger = screen.getByTestId('model-thinking-trigger');
    expect(trigger).toHaveTextContent('Claude Sonnet 4.5');
    expect(trigger).toHaveTextContent('Extra High');

    fireEvent.click(trigger);
    const bar = screen.getByTestId('thinking-segmented-bar');
    for (const verbatimLabel of ['Low', 'Medium', 'High', 'Extra High', 'Ultra']) {
      expect(within(bar).getByRole('button', { name: verbatimLabel })).toBeInTheDocument();
    }
  });

  it('(h) passes refresh=true to bridgeClient.listProjectFiles on manual refresh in FilesGitInspector', async () => {
    const listFilesSpy = vi.spyOn(bridgeClient, 'listProjectFiles').mockResolvedValue({
      project_id: 'proj_1',
      path: '',
      files: [
        { path: 'src/App.tsx', name: 'App.tsx', dir: 'src' },
        { path: 'src/main.tsx', name: 'main.tsx', dir: 'src' },
      ],
      total: 2,
      truncated: false,
    });
    vi.spyOn(bridgeClient, 'getProjectTree').mockResolvedValue({
      project_id: 'proj_1',
      path: '',
      entries: [],
    });

    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      activeSessionId: 'sess_1',
      rightPaneFilesSubTab: 'files',
      servers: [makeServer()],
      projectsByServer: {
        local: [
          { id: 'proj_1', name: 'agy-mobile', path: 'C:\\Work\\repo', git_branch: 'dev', dirty_count: 0, active_sessions: 1 },
        ],
      },
      sessionsByServer: { local: [makeSession()] },
    });

    render(<FilesGitInspector onOpenWorktrees={vi.fn()} />);
    const refreshBtn = screen.getByRole('button', { name: '刷新文件索引' });
    fireEvent.click(refreshBtn);

    await waitFor(() => {
      expect(listFilesSpy).toHaveBeenCalledWith(
        expect.objectContaining({ id: 'local' }),
        'proj_1',
        expect.objectContaining({ refresh: true })
      );
    });
  });
});
