import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { BridgeApiError, bridgeClient, formatBridgeErrorMessage } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import { Composer } from '../components/Composer';
import { COLLAPSED_PROJECTS_STORAGE_KEY, Sidebar } from '../components/Sidebar';
import { SettingsModal } from '../components/modals/SettingsModal';
import type { ManagedServer, ProjectSummary, ServerInfo, SessionSummary } from '../types/models';
import { isForbiddenGeminiPath, isPrivateOrMeshHost } from '../utils/pairing';
import { mergeConfigUpdate } from './chatAccumulator';
import {
  DB_EPOCH_STORAGE_KEY,
  LAYOUT_STORAGE_KEY,
  getServerDbEpoch,
  getServerLastAckedSeq,
  loadPersistedLayout,
  resetServerDbEpoch,
  resetServerLastAckedSeq,
  setServerLastAckedSeq,
  useAppStore,
} from './useAppStore';

function makeServer(id: string, overrides: Partial<ManagedServer> = {}): ManagedServer {
  return {
    id,
    isLocal: id === 'local',
    name: id === 'local' ? 'This PC (Local)' : `Node ${id}`,
    baseUrl: id === 'local' ? 'http://127.0.0.1:18787' : `http://100.64.0.10:8787`,
    remoteUrl: 'http://100.64.0.10:8787',
    token: `tok_${id}`,
    bypassProxy: true,
    pairingUri: '',
    connectionState: 'connected',
    latencyMs: 2,
    platform: 'windows/amd64',
    info: {
      server_name: id,
      bridge_version: '0.8.0',
      agy_version: '1.5.21',
      auth_status: 'authenticated',
      agy_ready: true,
      db_epoch: 'epoch-initial',
      latest_seq: 0,
      active_task_count: 0,
      pending_permission_count: 0,
    },
    proxyStatus: null,
    lastAckedSeq: 0,
    error: null,
    ...overrides,
  };
}

function makeSession(
  id: string,
  projectId = 'proj_1',
  overrides: Partial<SessionSummary> = {}
): SessionSummary {
  const now = '2026-12-11T10:00:00Z';
  return {
    session_id: id,
    project_id: projectId,
    cwd: projectId ? 'C:\\Users\\dev\\workspace\\app' : '',
    pool: 'standard',
    title: `Session ${id}`,
    status: 'idle',
    model: 'gemini-2.5-pro',
    thinking_level: 'extra_high',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: now,
    updated_at: now,
    ...overrides,
  };
}

function makeProject(id: string, name: string): ProjectSummary {
  return {
    id,
    name,
    path: `C:\\Users\\dev\\workspace\\${name}`,
    git_branch: 'main',
    dirty_count: 0,
    active_sessions: 1,
  };
}

describe('Wave 1 Desktop Regressions', () => {
  beforeEach(() => {
    localStorage.clear();
    useAppStore.getState().dispose();
    resetServerLastAckedSeq();
    resetServerDbEpoch(undefined, { persist: true });
    vi.spyOn(tauri, 'isTauri').mockReturnValue(false);
    vi.spyOn(tauri, 'isDemoMode').mockReturnValue(false);
    vi.spyOn(tauri, 'updateTrayBadge').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'showNativeNotification').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'bridgeWsConnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'bridgeWsDisconnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'deleteRemoteServer').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue({
      enabled: false,
      server: '',
      override_list: '',
      auto_config_url: '',
      resolved_http: '',
      resolved_https: '',
      resolved_no_proxy: '',
      source: 'wininet_registry',
    });
    vi.spyOn(tauri, 'getAppPreferences').mockResolvedValue({
      close_to_tray: true,
      launch_at_login: false,
      theme: 'light',
    });
    vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
    useAppStore.setState({
      demoMode: false,
      servers: [makeServer('local')],
      activeServerId: 'local',
      activeSessionId: null,
      projectsByServer: {},
      sessionsByServer: {},
      chatItemsBySession: {},
      configBySession: {},
      configTemplateByServer: {},
      commandsBySession: {},
      commandsTemplateByServer: {},
      contextUsageBySession: {},
      metricsBySession: {},
      activityBySession: {},
      parkedBySession: {},
      unreadBySession: {},
      pendingPermissions: [],
      queuedPromptsBySession: {},
      localQueuedPromptsBySession: {},
      parkedQueueBySession: {},
      securityWarningBySession: {},
      checkpointsBySession: {},
      branchesBySession: {},
      stagedAttachments: [],
      stagedAttachmentsBySession: {},
      btwCard: null,
      btwCardBySession: {},
      isSendingPrompt: false,
      sessionSearchQuery: '',
      draftProjectId: 'proj_1',
      draftWorktreePath: null,
      rightPaneOpen: false,
      toasts: [],
    });
  });

  afterEach(() => {
    useAppStore.getState().dispose();
    vi.restoreAllMocks();
  });

  it('defaults rightPaneOpen to false on fresh launch while honoring persisted layout', () => {
    expect(useAppStore.getInitialState().rightPaneOpen).toBe(false);
    expect(loadPersistedLayout().rightPaneOpen).toBe(false);

    localStorage.setItem(LAYOUT_STORAGE_KEY, JSON.stringify({ rightPaneOpen: true }));
    expect(loadPersistedLayout().rightPaneOpen).toBe(true);
  });

  it('renders thinking intensity labels verbatim from ACP configOptions', () => {
    useAppStore.setState({
      activeSessionId: 's1',
      sessionsByServer: { local: [makeSession('s1')] },
      configBySession: {
        'local::s1': {
          config_options: [
            {
              id: 'model',
              name: 'Model',
              category: 'model',
              current_value: 'gemini-2.5-pro',
              options: [{ value: 'gemini-2.5-pro', label: 'Gemini 2.5 Pro', description: '' }],
            },
            {
              id: 'thinking_level',
              name: 'Thinking',
              category: 'thought_level',
              current_value: 'extra_high',
              options: [
                { value: 'high', label: 'High', description: '' },
                { value: 'extra_high', label: 'Extra High', description: '' },
              ],
            },
          ],
          modes: [],
          current_mode_id: null,
        },
      },
    });

    render(<Composer />);
    const trigger = screen.getByTestId('model-thinking-trigger');
    expect(trigger).toHaveTextContent('Extra High');
    expect(trigger).not.toHaveTextContent('极高');
  });

  it('folds sidebar project groups with persistence, activity dot, auto-unfold, and visibleJumpIds sync', () => {
    const jumpSpy = vi.fn<(ids: string[]) => void>();
    useAppStore.setState({
      projectsByServer: {
        local: [makeProject('proj_1', 'alpha'), makeProject('proj_2', 'beta')],
      },
      sessionsByServer: {
        local: [
          makeSession('s_alpha_1', 'proj_1', { status: 'running' }),
          makeSession('s_alpha_2', 'proj_1', { status: 'waiting_permission' }),
          makeSession('s_beta_1', 'proj_2', { status: 'idle' }),
          makeSession('s_none_1', '', { status: 'error' }),
        ],
      },
    });

    const { rerender } = render(<Sidebar onVisibleJumpIdsChange={jumpSpy} />);
    expect(jumpSpy.mock.lastCall?.[0]).toEqual(['s_alpha_1', 's_alpha_2', 's_beta_1', 's_none_1']);

    // Fold proj_1
    fireEvent.click(screen.getByTestId('toggle-project-group-proj_1'));
    expect(screen.getByTestId('project-group-count-proj_1')).toHaveTextContent('2');
    // Highest priority across running + waiting_permission is approval
    expect(screen.getByTestId('project-group-activity-proj_1')).toHaveAttribute(
      'data-activity-kind',
      'approval'
    );
    expect(JSON.parse(localStorage.getItem(COLLAPSED_PROJECTS_STORAGE_KEY) || '{}')).toEqual({
      'local:proj_1': true,
    });
    expect(jumpSpy.mock.lastCall?.[0]).toEqual(['s_beta_1', 's_none_1']);

    // Fold projectless __none__ group
    fireEvent.click(screen.getByTestId('toggle-project-group-__none__'));
    expect(screen.getByTestId('project-group-count-__none__')).toHaveTextContent('1');
    expect(screen.getByTestId('project-group-activity-__none__')).toHaveAttribute(
      'data-activity-kind',
      'failed'
    );
    expect(jumpSpy.mock.lastCall?.[0]).toEqual(['s_beta_1']);

    // Auto-unfold when attentionOnly is enabled
    fireEvent.click(screen.getByRole('button', { name: /待处理/ }));
    expect(screen.queryByTestId('project-group-count-proj_1')).toBeNull();
    expect(screen.getByText('Session s_alpha_2')).toBeInTheDocument();
    expect(screen.getByText('Session s_none_1')).toBeInTheDocument();
    // Turn off attentionOnly -> folds back
    fireEvent.click(screen.getByRole('button', { name: '全部' }));
    expect(screen.getByTestId('project-group-count-proj_1')).toHaveTextContent('2');

    // Auto-unfold when searchQuery is non-empty
    act(() => {
      useAppStore.getState().setSessionSearchQuery('alpha');
    });
    rerender(<Sidebar onVisibleJumpIdsChange={jumpSpy} />);
    expect(screen.queryByTestId('project-group-count-proj_1')).toBeNull();
    expect(screen.getByText('Session s_alpha_1')).toBeInTheDocument();
  });

  it('tracks lastAckedSeq outside reactive servers[] and lazily clones only mutated session maps', async () => {
    let wsFrame: ((p: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      wsFrame = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onBridgeWsState').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
      status: 'running',
      local_url: 'http://127.0.0.1:18787',
      remote_url: '',
      token: 'tok_local',
      server_name: 'DevBox',
      pairing_uri: '',
    });
    const info: ServerInfo = {
      server_name: 'DevBox',
      bridge_version: '0.8.0',
      agy_version: '1.5.21',
      auth_status: 'authenticated',
      agy_ready: true,
      db_epoch: 'epoch-1',
      latest_seq: 1,
      active_task_count: 1,
      pending_permission_count: 0,
    };
    const sess = makeSession('s1', 'proj_1', { status: 'running' });
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({ info, latencyMs: 1 });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([sess]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([makeProject('proj_1', 'app')]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue({
      mode: 'direct',
      enabled: false,
      source: 'direct',
      http_proxy: '',
      https_proxy: '',
      all_proxy: '',
      no_proxy: '',
      reload_pending: false,
    });
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: sess,
      session_id: 's1',
      config: { config_options: [], modes: [], current_mode_id: null },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({ events: [], latest_seq: 1 });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({
      activity: null,
      queued_prompts: [],
    });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
      root_session_id: 's1',
      current_session_id: 's1',
      branches: [sess],
    });

    await useAppStore.getState().initialize();
    const serversBefore = useAppStore.getState().servers;
    const configsBefore = useAppStore.getState().configBySession;
    const commandsBefore = useAppStore.getState().commandsBySession;
    const usageBefore = useAppStore.getState().contextUsageBySession;
    const activityBefore = useAppStore.getState().activityBySession;

    wsFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 10,
        ts: '2026-12-11T10:00:05Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'hello streaming' },
      }),
    });

    await waitFor(() => expect(getServerLastAckedSeq('local')).toBe(10));
    const after = useAppStore.getState();
    expect(after.servers).toBe(serversBefore);
    expect(after.configBySession).toBe(configsBefore);
    expect(after.commandsBySession).toBe(commandsBefore);
    expect(after.contextUsageBySession).toBe(usageBefore);
    expect(after.activityBySession).toBe(activityBefore);
    expect(after.chatItemsBySession['local::s1']).toHaveLength(1);
  });

  it('keeps waiting_permission status across subsequent streaming updates while permission is pending', async () => {
    let wsFrame: ((p: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      wsFrame = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onBridgeWsState').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
      status: 'running',
      local_url: 'http://127.0.0.1:18787',
      remote_url: '',
      token: 'tok_local',
      server_name: 'DevBox',
      pairing_uri: '',
    });
    const sess = makeSession('s1', 'proj_1', { status: 'running' });
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: makeServer('local').info!,
      latencyMs: 1,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([sess]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockRejectedValue(new Error('skip'));
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: sess,
      session_id: 's1',
      config: { config_options: [], modes: [], current_mode_id: null },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({ events: [], latest_seq: 0 });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({
      activity: null,
      queued_prompts: [],
    });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
      root_session_id: 's1',
      current_session_id: 's1',
      branches: [sess],
    });

    await useAppStore.getState().initialize();

    wsFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 1,
        ts: '2026-12-11T10:00:01Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'session_status', status: 'running' },
      }),
    });
    wsFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 2,
        ts: '2026-12-11T10:00:02Z',
        session_id: 's1',
        type: 'permission.requested',
        payload: { req_id: 'perm_1', session_id: 's1', tool_name: 'run_command', risk_level: 'high' },
      }),
    });
    await waitFor(() =>
      expect(useAppStore.getState().sessionsByServer.local[0].status).toBe('waiting_permission')
    );

    wsFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 3,
        ts: '2026-12-11T10:00:03Z',
        session_id: 's1',
        type: 'session.update',
        payload: { kind: 'message_chunk', text: 'still waiting' },
      }),
    });
    await waitFor(() => expect(getServerLastAckedSeq('local')).toBe(3));
    expect(useAppStore.getState().sessionsByServer.local[0].status).toBe('waiting_permission');
  });

  it('preserves auto_approve_all inside mergeConfigUpdate unless explicitly overridden', () => {
    const current = {
      config_options: [],
      modes: [{ id: 'default', name: 'Default', description: '' }],
      current_mode_id: 'default',
      auto_approve_all: true,
    };
    const merged = mergeConfigUpdate(current, { current_mode_id: 'plan' });
    expect(merged.auto_approve_all).toBe(true);
    expect(merged.current_mode_id).toBe('plan');

    const disabled = mergeConfigUpdate(merged, { auto_approve_all: false });
    expect(disabled.auto_approve_all).toBe(false);
  });

  it('scopes /btw per session, awaits rejection without clearing, and preserves card if promotion fails', async () => {
    useAppStore.setState({
      activeServerId: 'local',
      activeSessionId: 's1',
      sessionsByServer: { local: [makeSession('s1'), makeSession('s2')] },
    });
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: makeSession('s2'),
      session_id: 's2',
      config: { config_options: [], modes: [], current_mode_id: null },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({ events: [], latest_seq: 0 });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({
      activity: null,
      queued_prompts: [],
    });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
      root_session_id: 's2',
      current_session_id: 's2',
      branches: [],
    });

    const btwSpy = vi
      .spyOn(bridgeClient, 'askSessionBtw')
      .mockRejectedValueOnce(new BridgeApiError(503, 'agy_starting', 'starting', true))
      .mockResolvedValueOnce({ question: 'status?', answer: 'ok', duration_ms: 120 });

    const failed = await useAppStore.getState().sendPrompt('/btw status?');
    expect(failed).toBe(false);
    expect(useAppStore.getState().btwCard?.status).toBe('error');
    expect(useAppStore.getState().btwCard?.error).toBe('正在连接 agy 运行时，请稍后重试。');

    const retried = await useAppStore.getState().retryBtwCard();
    expect(retried).toBe(true);
    expect(btwSpy).toHaveBeenCalledTimes(2);
    expect(useAppStore.getState().btwCard?.answer).toBe('ok');

    // Switching to s2 hides s1's card; switching back restores it
    await useAppStore.getState().selectSession('local', 's2');
    expect(useAppStore.getState().btwCard).toBeNull();
    await useAppStore.getState().selectSession('local', 's1');
    expect(useAppStore.getState().btwCard?.question).toBe('status?');

    // Promotion keeps the card intact when sendPrompt returns false
    useAppStore.setState({ isSendingPrompt: true });
    await useAppStore.getState().sendBtwToMain();
    expect(useAppStore.getState().btwCard?.question).toBe('status?');
  });

  it('scopes stagedAttachments per session and revokes blob URLs on remove, send, delete, server removal, and dispose', async () => {
    let urlCounter = 0;
    const origCreate = Object.getOwnPropertyDescriptor(URL, 'createObjectURL');
    const origRevoke = Object.getOwnPropertyDescriptor(URL, 'revokeObjectURL');
    const createSpy = vi.fn(() => `blob:mock-${++urlCounter}`);
    const revokeSpy = vi.fn();
    Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: createSpy });
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: revokeSpy });
    try {
    vi.spyOn(bridgeClient, 'uploadAttachment').mockImplementation(async (_t, _sid, input) => ({
      attachment_id: `up_${input.filename}`,
      kind: 'image',
      filename: input.filename,
      mime_type: input.mimeType,
      size: 4,
    }));
    vi.spyOn(bridgeClient, 'sendPrompt').mockResolvedValue({
      turn_id: 't1',
      queue_id: '',
      accepted: true,
      queued: false,
      position: 0,
    });
    vi.spyOn(bridgeClient, 'deleteSession').mockResolvedValue(undefined);

    useAppStore.setState({
      demoMode: false,
      servers: [makeServer('local'), makeServer('rem_1')],
      activeServerId: 'local',
      activeSessionId: 's1',
      sessionsByServer: {
        local: [makeSession('s1'), makeSession('s2')],
        rem_1: [makeSession('sr1')],
      },
    });
    const img = (name: string) => new File(['abcd'], name, { type: 'image/png' });

    // Stage 2 images on s1; switch to s2 -> s1's images stay scoped and are NOT revoked on switch
    await useAppStore.getState().stageFiles([img('remove.png'), img('send.png')]);
    expect(createSpy).toHaveBeenCalledTimes(2);
    useAppStore.setState((s) => ({
      activeSessionId: 's2',
      stagedAttachments: s.stagedAttachmentsBySession['local::s2'] ?? [],
    }));
    await useAppStore.getState().stageFiles([img('delete-sess.png')]);
    expect(revokeSpy).not.toHaveBeenCalled();

    // Remove on s1
    const removeId = useAppStore.getState().stagedAttachmentsBySession['local::s1'][0].localId;
    useAppStore.setState((s) => ({
      activeSessionId: 's1',
      stagedAttachments: s.stagedAttachmentsBySession['local::s1'] ?? [],
    }));
    useAppStore.getState().removeStagedAttachment(removeId);
    expect(revokeSpy).toHaveBeenCalledWith('blob:mock-1');

    // Send on s1 revokes sent attachment without wiping s2
    await useAppStore.getState().sendPrompt('with image');
    expect(revokeSpy).toHaveBeenCalledWith('blob:mock-2');
    expect(useAppStore.getState().stagedAttachmentsBySession['local::s2']).toHaveLength(1);

    // Delete s2 revokes s2's blob URL
    await useAppStore.getState().deleteSession('local', 's2');
    expect(revokeSpy).toHaveBeenCalledWith('blob:mock-3');

    // Remove remote server revokes remote session's blob URL
    useAppStore.setState({ activeServerId: 'rem_1', activeSessionId: 'sr1', stagedAttachments: [] });
    await useAppStore.getState().stageFiles([img('remote.png')]);
    await useAppStore.getState().removeRemoteServer('rem_1');
    expect(revokeSpy).toHaveBeenCalledWith('blob:mock-4');

    // Dispose revokes any remaining staged blob URL
    useAppStore.setState({ activeServerId: 'local', activeSessionId: 's1', stagedAttachments: [] });
    await useAppStore.getState().stageFiles([img('dispose.png')]);
    useAppStore.getState().dispose();
    expect(revokeSpy).toHaveBeenCalledWith('blob:mock-5');
    } finally {
      if (origCreate) Object.defineProperty(URL, 'createObjectURL', origCreate);
      else delete (URL as unknown as Record<string, unknown>).createObjectURL;
      if (origRevoke) Object.defineProperty(URL, 'revokeObjectURL', origRevoke);
      else delete (URL as unknown as Record<string, unknown>).revokeObjectURL;
    }
  });

  it('keeps same-epoch live history when a parallel REST refresh finishes behind the WS cursor', async () => {
    localStorage.setItem(DB_EPOCH_STORAGE_KEY, JSON.stringify({ local: 'epoch-E' }));
    setServerLastAckedSeq('local', 100);
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: { ...makeServer('local').info!, db_epoch: 'epoch-E', latest_seq: 100 }, latencyMs: 1,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    let finishProjects: (() => void) | undefined;
    vi.spyOn(bridgeClient, 'listProjects').mockImplementation(() => new Promise((resolve) => {
      finishProjects = () => resolve([]);
    }));
    vi.spyOn(bridgeClient, 'getSystemProxy').mockRejectedValue(new Error('skip'));
    const pending = useAppStore.getState().refreshServer('local');
    await waitFor(() => expect(finishProjects).toBeDefined());
    // A live event arrives while the companion REST request is still pending.
    setServerLastAckedSeq('local', 101);
    const liveHistory = [{ kind: 'system_notice' as const, id: 'live', seq: 101, timestamp: '', message: 'live' }];
    useAppStore.setState({ chatItemsBySession: { 'local::s1': liveHistory } });
    finishProjects!();
    await pending;
    expect(getServerLastAckedSeq('local')).toBe(101);
    expect(useAppStore.getState().chatItemsBySession['local::s1']).toBe(liveHistory);
    expect(new URL(vi.mocked(tauri.bridgeWsConnect).mock.lastCall![0].ws_url).searchParams.get('after_seq')).toBe('101');
  });

  it('discards held old-epoch REST info after a WebSocket epoch reset', async () => {
    let wsFrameHandler: ((payload: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      wsFrameHandler = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onBridgeWsState').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
      status: 'running', local_url: 'http://127.0.0.1:18787', remote_url: '',
      token: 'tok_local', server_name: 'Local', pairing_uri: '',
    });
    localStorage.setItem(DB_EPOCH_STORAGE_KEY, JSON.stringify({ local: 'epoch-E' }));
    const oldInfo = { info: { ...makeServer('local').info!, db_epoch: 'epoch-E', latest_seq: 100 }, latencyMs: 1 };
    const infoSpy = vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue(oldInfo);
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    const projectsSpy = vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockRejectedValue(new Error('skip'));
    await useAppStore.getState().initialize();

    let finishInfo!: (value: Awaited<ReturnType<typeof bridgeClient.getInfo>>) => void;
    infoSpy.mockImplementationOnce(() => new Promise((resolve) => { finishInfo = resolve; }));
    const heldRefresh = useAppStore.getState().refreshServer('local');
    expect(finishInfo).toBeDefined();
    const freshSession = makeSession('same-id', '', { title: 'Current epoch session', latest_seq: 11 });
    wsFrameHandler!({ server_id: 'local', data: JSON.stringify({
      seq: 0, ts: '', session_id: '', type: 'sync.snapshot',
      payload: { db_epoch: 'epoch-E2', latest_seq: 10, sessions_summary: [freshSession], pending_permissions: [] },
    }) });
    wsFrameHandler!({ server_id: 'local', data: JSON.stringify({
      seq: 11, ts: '', session_id: freshSession.session_id, type: 'session.updated', payload: { session: freshSession },
    }) });
    await waitFor(() => {
      expect(getServerDbEpoch('local')).toBe('epoch-E2');
      expect(getServerLastAckedSeq('local')).toBe(11);
    });
    const freshHistory = [{ kind: 'system_notice' as const, id: 'fresh', seq: 11, timestamp: '', message: 'Current epoch history' }];
    useAppStore.setState({ chatItemsBySession: { 'local::same-id': freshHistory } });
    const projectsCalls = projectsSpy.mock.calls.length;
    const wsCalls = vi.mocked(tauri.bridgeWsConnect).mock.calls.length;
    finishInfo(oldInfo);
    await heldRefresh;
    expect(getServerDbEpoch('local')).toBe('epoch-E2');
    expect(getServerLastAckedSeq('local')).toBe(11);
    expect(useAppStore.getState().sessionsByServer.local?.[0].title).toBe('Current epoch session');
    expect(useAppStore.getState().chatItemsBySession['local::same-id']).toBe(freshHistory);
    expect(projectsSpy).toHaveBeenCalledTimes(projectsCalls);
    expect(tauri.bridgeWsConnect).toHaveBeenCalledTimes(wsCalls);
  });

  it.each([
    ['', 'epoch-E', 100, 100, false],
    ['epoch-E', '', 100, 100, false],
    ['', 'epoch-E', 101, 100, true],
    ['epoch-E', '', 101, 100, true],
    ['', '', 101, 100, true],
  ] as const)('uses legacy sequence fallback for epoch transition %s -> %s (%i/%i)', async (storedEpoch, remoteEpoch, localSeq, latestSeq, reset) => {
    localStorage.setItem(DB_EPOCH_STORAGE_KEY, JSON.stringify({ local: storedEpoch }));
    setServerLastAckedSeq('local', localSeq);
    useAppStore.setState({ chatItemsBySession: {
      'local::s1': [{ kind: 'system_notice', id: 'old', seq: 1, timestamp: '', message: 'history' }],
    } });
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: { ...makeServer('local').info!, db_epoch: remoteEpoch, latest_seq: latestSeq }, latencyMs: 1,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockRejectedValue(new Error('skip'));
    await useAppStore.getState().refreshServer('local');
    expect(getServerLastAckedSeq('local')).toBe(reset ? 0 : localSeq);
    expect(useAppStore.getState().chatItemsBySession['local::s1'] === undefined).toBe(reset);
  });

  it('resets lastAckedSeq to 0 and clears stale chat items when db_epoch changes', async () => {
    localStorage.setItem(DB_EPOCH_STORAGE_KEY, JSON.stringify({ local: 'epoch-old' }));
    setServerLastAckedSeq('local', 88);
    useAppStore.setState({
      chatItemsBySession: {
        'local::s1': [
          { kind: 'system_notice', id: 'old', seq: 1, timestamp: '', message: 'stale' },
        ],
      },
    });
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: { ...makeServer('local').info!, db_epoch: 'epoch-new', latest_seq: 120 },
      latencyMs: 1,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockRejectedValue(new Error('skip'));

    await useAppStore.getState().refreshServer('local');
    expect(getServerDbEpoch('local')).toBe('epoch-new');
    expect(getServerLastAckedSeq('local')).toBe(0);
    expect(useAppStore.getState().chatItemsBySession['local::s1']).toBeUndefined();
    const wsCall = vi.mocked(tauri.bridgeWsConnect).mock.lastCall?.[0];
    expect(new URL(wsCall!.ws_url).searchParams.get('after_seq')).toBe('0');
  });

  it('handles WS close code 4401 by refreshing local token once and marking remote server for re-pairing', async () => {
    let wsStateCb: ((p: tauri.BridgeWsStatePayload) => void) | undefined;
    vi.spyOn(tauri, 'onBridgeWsEvent').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onBridgeWsState').mockImplementation(async (cb) => {
      wsStateCb = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
    const localInfoSpy = vi
      .spyOn(tauri, 'getLocalBridgeInfo')
      .mockResolvedValueOnce({
        status: 'running',
        local_url: 'http://127.0.0.1:18787',
        remote_url: '',
        token: 'tok_old',
        server_name: 'DevBox',
        pairing_uri: '',
      })
      .mockResolvedValueOnce({
        status: 'running',
        local_url: 'http://127.0.0.1:18787',
        remote_url: '',
        token: 'tok_fresh',
        server_name: 'DevBox',
        pairing_uri: '',
      });
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: makeServer('local').info!,
      latencyMs: 1,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockRejectedValue(new Error('skip'));

    await useAppStore.getState().initialize();
    useAppStore.setState((s) => ({ servers: [...s.servers, makeServer('rem_1')] }));

    // Remote 4401 -> auth_error with unified Chinese message
    wsStateCb?.({ server_id: 'rem_1', state: 'disconnected', code: 4401, reason: 'token rotated' });
    const remote = useAppStore.getState().servers.find((s) => s.id === 'rem_1');
    expect(remote?.connectionState).toBe('auth_error');
    expect(remote?.error).toBe('认证令牌已轮换，请重新配对');

    // Local 4401 -> silently refreshes token and reconnects once
    wsStateCb?.({ server_id: 'local', state: 'disconnected', code: 4401, reason: 'token rotated' });
    await waitFor(() => expect(localInfoSpy).toHaveBeenCalledTimes(2));
    await waitFor(() => {
      const local = useAppStore.getState().servers.find((s) => s.id === 'local');
      expect(local?.token).toBe('tok_fresh');
    });
    expect(vi.mocked(tauri.bridgeWsConnect).mock.lastCall?.[0].token).toBe('tok_fresh');
  });

  it('rejects NTFS trailing-dot, space, verbatim prefix, and ADS .gemini paths plus non-IPv6 fd* hostnames', () => {
    expect(isForbiddenGeminiPath('C:\\Users\\dev\\.gemini.\\oauth.json')).toBe(true);
    expect(isForbiddenGeminiPath('C:\\Users\\dev\\.gemini \\oauth.json')).toBe(true);
    expect(isForbiddenGeminiPath('C:\\Users\\dev\\.gemini:stream')).toBe(true);
    expect(isForbiddenGeminiPath('\\\\?\\C:\\Users\\dev\\.GEMINI.\\creds')).toBe(true);
    expect(isForbiddenGeminiPath('C:\\Users\\dev\\workspace\\gemini-demo')).toBe(false);

    expect(isPrivateOrMeshHost('fdic.gov')).toBe(false);
    expect(isPrivateOrMeshHost('fcc.gov')).toBe(false);
    expect(isPrivateOrMeshHost('fd12:3456::1')).toBe(true);
    expect(isPrivateOrMeshHost('[fe80::1]')).toBe(true);
  });

  it('resets draftWorktreePath when draftProjectId changes and formats 503 agy_starting cleanly', () => {
    useAppStore.setState({
      draftProjectId: 'proj_1',
      draftWorktreePath: 'C:\\Users\\dev\\workspace\\alpha-wt',
    });
    useAppStore.getState().setDraftProjectId('proj_2');
    expect(useAppStore.getState().draftProjectId).toBe('proj_2');
    expect(useAppStore.getState().draftWorktreePath).toBeNull();

    expect(formatBridgeErrorMessage(new BridgeApiError(503, 'agy_starting', 'booting', true))).toBe(
      '正在连接 agy 运行时，请稍后重试。'
    );
  });

  it('shows proxy credential hint and preserves masked manual_url when updating NO_PROXY', async () => {
    const updateSpy = vi.spyOn(useAppStore.getState(), 'updateProxyConfig').mockResolvedValue();
    useAppStore.setState({
      servers: [
        makeServer('local', {
          proxyStatus: {
            mode: 'manual',
            enabled: true,
            source: 'manual',
            http_proxy: 'http://alice:***@127.0.0.1:7897',
            https_proxy: 'http://alice:***@127.0.0.1:7897',
            all_proxy: '',
            no_proxy: 'localhost',
            manual_url: 'http://alice:***@127.0.0.1:7897',
            manual_no_proxy: 'localhost',
            manual_has_credentials: true,
            reload_pending: false,
          },
        }),
      ],
    });

    render(<SettingsModal />);
    expect(screen.getByTestId('proxy-credentials-hint')).toHaveTextContent(
      '密码已隐藏，留空修改或保持不变即可保留原凭据'
    );
    const noProxyInput = screen.getByDisplayValue('localhost');
    fireEvent.change(noProxyInput, { target: { value: 'localhost,10.*' } });
    fireEvent.click(screen.getByRole('button', { name: '应用代理设置' }));

    await waitFor(() =>
      expect(updateSpy).toHaveBeenCalledWith({
        mode: 'manual',
        manual_url: 'http://alice:***@127.0.0.1:7897',
        manual_no_proxy: 'localhost,10.*',
        apply_now: true,
      })
    );
  });
});
