import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import type { EventEnvelope, ManagedServer, ProjectSummary, SessionSummary } from '../types/models';
import {
  DRAFT_PREWARM_DEBOUNCE_MS,
  LAST_MODEL_CONFIG_STORAGE_KEY,
  LAST_PROJECT_STORAGE_KEY,
  PROJECT_FILTER_ALL,
  PROJECT_FILTER_NONE,
  loadLastModelConfigByServer,
  resolveDefaultDraftProjectId,
  useAppStore,
} from './useAppStore';

function makeServer(id: string, name: string, url: string): ManagedServer {
  return {
    id,
    isLocal: id === 'local',
    name,
    baseUrl: url,
    remoteUrl: url,
    token: 'tok_test',
    bypassProxy: true,
    pairingUri: '',
    connectionState: 'connected',
    latencyMs: 5,
    platform: 'windows/amd64',
    info: null,
    proxyStatus: null,
    lastAckedSeq: 0,
    error: null,
  };
}

function makeSession(sessionId: string, projectId: string): SessionSummary {
  return {
    session_id: sessionId,
    project_id: projectId,
    cwd: 'C:\\dev\\repo',
    pool: 'standard',
    title: `Session ${sessionId}`,
    status: 'idle',
    model: 'gemini-2.5-pro',
    thinking_level: 'medium',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: '2026-12-01T10:00:00Z',
    updated_at: '2026-12-01T10:00:00Z',
  };
}

function stubLiveBridge(latestSeq: number) {
  let onFrame: ((frame: tauri.BridgeWsEventPayload) => void) | undefined;
  vi.spyOn(tauri, 'isDemoMode').mockReturnValue(false);
  vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (callback) => {
    onFrame = callback;
    return () => {};
  });
  vi.spyOn(tauri, 'onBridgeWsState').mockResolvedValue(() => {});
  vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
  vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
  vi.spyOn(tauri, 'getAppPreferences').mockResolvedValue({
    close_to_tray: true, launch_at_login: false, theme: 'light',
  });
  vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
    status: 'running', local_url: 'http://127.0.0.1:18787', remote_url: '',
    token: 'tok_local', server_name: 'PC', pairing_uri: '',
  });
  vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
  vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue(null as never);
  const info = {
    server_name: 'Windows', bridge_version: '1.1.0', agy_version: '1.5',
    auth_status: 'authenticated' as const, agy_ready: true, latest_seq: latestSeq,
    active_task_count: 0, pending_permission_count: 0,
  };
  const getInfo = vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({ info, latencyMs: 1 });
  const listSessions = vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
  vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
  vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
  vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);
  const emit = (seq: number, type: string, session_id: string, payload: EventEnvelope['payload']) => {
    onFrame?.({
      server_id: 'local',
      data: JSON.stringify({ seq, ts: '2026-12-02T00:00:00Z', type, session_id, payload }),
    });
  };
  return { emit, info, getInfo, listSessions };
}

describe('useAppStore Live Bridge Behavior', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    window.localStorage.clear();
    vi.spyOn(tauri, 'bridgeWsConnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'updateTrayBadge').mockResolvedValue(undefined);
    useAppStore.setState({
      demoMode: false,
      rightPaneOpen: false,
      servers: [
        makeServer('local', 'This PC', 'http://127.0.0.1:18787'),
        makeServer('remote_1', 'ubuntu-gpu', 'http://100.64.0.14:8787'),
      ],
      activeServerId: 'local',
      activeSessionId: null,
      sidebarCollapsed: false,
      selectedProjectFilter: PROJECT_FILTER_ALL,
      lastProjectByServer: {},
      lastModelConfigByServer: {},
      configTemplateByServer: {},
      draftProjectId: PROJECT_FILTER_NONE,
      draftProjectManuallySelected: false,
      draftModelManuallySelected: false,
      draftSandbox: false,
      draftAdditionalDirs: [],
      composerDraftText: '',
      composerDraftNonce: 0,
      stagedAttachments: [],
      pendingDraftMessage: null,
      isSendingPrompt: false,
      projectsByServer: {},
      sessionsByServer: {},
      chatItemsBySession: {},
      configBySession: {},
      commandsBySession: {},
      contextUsageBySession: {},
      metricsBySession: {},
      activityBySession: {},
      queuedPromptsBySession: {},
      branchesBySession: {},
      parkedBySession: {},
      btwCard: null,
      pendingPermissions: [],
      globalAutoApproveByServer: {},
      gitStatus: null,
      diffFiles: [],
      selectedDiffPath: null,
      gitLog: [],
      fileTreeByPath: {},
      workspaceFileIndex: [],
      currentTreePath: '',
      selectedFile: null,
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('reconnects at the last received event and keeps the first baseline until a frame arrives', async () => {
    const { emit, info, getInfo } = stubLiveBridge(14);
    const connect = vi.mocked(tauri.bridgeWsConnect);
    const resumeSeq = () => new URL(connect.mock.lastCall![0].ws_url).searchParams.get('after_seq');
    await useAppStore.getState().initialize();
    expect(resumeSeq()).toBe('14');
    expect(useAppStore.getState().servers[0].lastAckedSeq).toBe(0);

    emit(0, 'sync.snapshot', '', {
      latest_seq: 19,
      sessions_summary: [makeSession('reconnect-shared', '')],
    });
    await vi.waitFor(() => expect(useAppStore.getState().sessionsByServer.local).toHaveLength(1));
    expect(useAppStore.getState().servers[0].lastAckedSeq).toBe(0);

    getInfo.mockResolvedValue({ info: { ...info, latest_seq: 20 }, latencyMs: 1 });
    await useAppStore.getState().refreshServer('local');
    expect(resumeSeq()).toBe('14');

    emit(17, 'test.replay', '', {});
    emit(16, 'test.replay', '', {});
    await vi.waitFor(() => expect(useAppStore.getState().servers[0].lastAckedSeq).toBe(17));
    await useAppStore.getState().refreshServer('local');
    expect(resumeSeq()).toBe('17');
  });

  it('paginates session history and retains live messages received during the load', async () => {
    const { emit } = stubLiveBridge(0);
    await useAppStore.getState().initialize();
    const sid = 'hydrate-shared';
    const key = `local::${sid}`;
    const ts = '2026-12-02T00:00:00Z';
    const page = Array.from({ length: 500 }, (_, i) => ({
      seq: i + 1, ts, session_id: sid, type: 'test.history', payload: {},
    }));
    const events = vi.spyOn(bridgeClient, 'getSessionEvents')
      .mockResolvedValueOnce({ events: page, latest_seq: 501 })
      .mockResolvedValueOnce({
        latest_seq: 501,
        events: [{
          seq: 501, ts, session_id: sid, type: 'turn.started',
          payload: { turn_id: 'older', user_message: 'Second page message' },
        }],
      });
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: makeSession(sid, ''), session_id: sid,
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({ activity: null, queued_prompts: [] });
    vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
      root_session_id: sid, current_session_id: sid, branches: [],
    });
    let releaseCommands!: () => void;
    vi.spyOn(bridgeClient, 'getSessionCommands').mockImplementation(
      () => new Promise((resolve) => { releaseCommands = () => resolve([]); })
    );
    const selection = useAppStore.getState().selectSession('local', sid);
    await vi.waitFor(() => expect(events).toHaveBeenCalledTimes(2));
    expect(events.mock.calls.map(([, , cursor]) => cursor)).toEqual([0, 500]);

    emit(502, 'turn.started', sid, { turn_id: 'mobile', user_message: 'Mobile asked' });
    emit(503, 'session.update', sid, { kind: 'message_chunk', text: 'Model answered' });
    emit(504, 'turn.completed', sid, { turn_id: 'mobile' });
    await vi.waitFor(() => expect(useAppStore.getState().chatItemsBySession[key]).toHaveLength(2));
    releaseCommands();
    await selection;
    expect(useAppStore.getState().chatItemsBySession[key]).toMatchObject([
      { kind: 'user_message', text: 'Second page message' },
      { kind: 'user_message', text: 'Mobile asked' },
      { kind: 'agent_message', text: 'Model answered' },
    ]);
  });

  it('applies remote session creation and deletion from live lifecycle events', async () => {
    const { emit, listSessions } = stubLiveBridge(0);
    await useAppStore.getState().initialize();
    const session = makeSession('mobile-new', '');
    const sid = session.session_id;
    const key = `local::${sid}`;
    emit(1, 'session.created', sid, { session });
    emit(2, 'turn.started', sid, { turn_id: 'mobile', user_message: 'Mobile asked' });
    emit(3, 'session.update', sid, { kind: 'message_chunk', text: 'Model answered' });
    emit(4, 'turn.completed', sid, { turn_id: 'mobile' });
    await vi.waitFor(() => {
      expect(useAppStore.getState().sessionsByServer.local).toMatchObject([session]);
      expect(useAppStore.getState().chatItemsBySession[key]).toHaveLength(2);
    });
    expect(listSessions).toHaveBeenCalledTimes(1);
    useAppStore.setState({ activeSessionId: sid });

    emit(5, 'session.deleted', sid, {});
    await vi.waitFor(() => expect(useAppStore.getState().servers[0].lastAckedSeq).toBe(5));
    expect(useAppStore.getState().sessionsByServer.local).toEqual([]);
    expect(useAppStore.getState().activeSessionId).toBeNull();
    expect(useAppStore.getState().chatItemsBySession[key]).toBeUndefined();
  });

  it('looks up a remote turn in an unknown session when a legacy bridge omits creation events', async () => {
    const { emit, listSessions } = stubLiveBridge(0);
    await useAppStore.getState().initialize();
    const session = makeSession('legacy-mobile', '');
    listSessions.mockResolvedValue([session]);
    emit(1, 'turn.started', session.session_id, { turn_id: 'legacy', user_message: 'Legacy mobile asked' });
    await vi.waitFor(() => expect(useAppStore.getState().sessionsByServer.local).toContainEqual(session));
    expect(listSessions).toHaveBeenCalledTimes(2);
  });

  it('keeps authoritative rewind statistics after replaying the surviving history', async () => {
    const { emit } = stubLiveBridge(0);
    await useAppStore.getState().initialize();
    const session = makeSession('remote-rewound', '');
    const sid = session.session_id;
    const key = `local::${sid}`;
    const ts = '2026-12-02T00:00:00Z';
    const completed = {
      seq: 2, ts, session_id: sid, type: 'turn.completed',
      payload: {
        usage: { used_tokens: 250, context_window_size: 1_000 },
        session_metrics: { turn_count: 2, total_tokens: 250 },
      },
    };
    emit(1, 'session.created', sid, { session });
    emit(completed.seq, completed.type, sid, completed.payload);
    await vi.waitFor(() => {
      expect(useAppStore.getState().contextUsageBySession[key]?.used_tokens).toBe(250);
      expect(useAppStore.getState().metricsBySession[key]?.turn_count).toBe(2);
    });

    const rewound = {
      seq: 3, ts, session_id: sid, type: 'session.rewound',
      payload: { usage: null, session_metrics: { turn_count: 1, total_tokens: 100 } },
    };
    const events = vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({
      latest_seq: 3, events: [completed, rewound],
    });
    emit(rewound.seq, rewound.type, sid, rewound.payload);
    await vi.waitFor(() => {
      expect(events).toHaveBeenCalledTimes(1);
      expect(useAppStore.getState().contextUsageBySession[key]).toBeUndefined();
      expect(useAppStore.getState().metricsBySession[key]?.turn_count).toBe(1);
    });

    const fullyRewound = { ...rewound, seq: 4, payload: { usage: null, session_metrics: null } };
    events.mockResolvedValue({ latest_seq: 4, events: [fullyRewound] });
    emit(fullyRewound.seq, fullyRewound.type, sid, fullyRewound.payload);
    await vi.waitFor(() => {
      expect(events).toHaveBeenCalledTimes(2);
      expect(useAppStore.getState().metricsBySession[key]).toBeUndefined();
    });
  });

  it('keeps newer live turns and queued prompts when the local rewind response arrives late', async () => {
    const { emit } = stubLiveBridge(0);
    await useAppStore.getState().initialize();
    const session = makeSession('late-rewind-response', '');
    const sid = session.session_id;
    const key = `local::${sid}`;
    emit(1, 'session.created', sid, { session });
    await vi.waitFor(() => expect(useAppStore.getState().sessionsByServer.local).toHaveLength(1));
    useAppStore.setState({ activeSessionId: sid });

    let respond!: (value: Awaited<ReturnType<typeof bridgeClient.rewindSession>>) => void;
    vi.spyOn(bridgeClient, 'rewindSession').mockImplementation(
      () => new Promise((resolve) => { respond = resolve; })
    );
    const events = vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({ events: [], latest_seq: 4 });
    const request = useAppStore.getState().rewindSession(1);
    emit(2, 'session.rewound', sid, { target_seq: 1 });
    emit(3, 'turn.started', sid, { turn_id: 'newer', user_message: 'Newer turn' });
    emit(4, 'turn.queued', sid, { queue_id: 'another', text: 'Next up', position: 1 });
    await vi.waitFor(() => expect(useAppStore.getState().servers[0].lastAckedSeq).toBe(4));
    respond({ session, rewind_event_seq: 2, rewound_to_seq: 1, restored_text: 'Edit me' });
    expect(await request).toBe(true);
    expect(useAppStore.getState().sessionsByServer.local[0].status).toBe('running');
    expect(useAppStore.getState().queuedPromptsBySession[key]).toMatchObject([{ queue_id: 'another' }]);
    expect(useAppStore.getState().composerDraftText).toBe('Edit me');
    expect(events).toHaveBeenCalledTimes(1);
  });

  it.each(['refreshServer', 'syncServerProjectsAndSessions'] as const)(
    '%s preserves live changes while accepting unrelated REST sessions',
    async (refresh) => {
      const { emit, listSessions } = stubLiveBridge(0);
      await useAppStore.getState().initialize();
      const removed = makeSession('removed-during-refresh', '');
      const started = makeSession('started-during-refresh', '');
      const created = makeSession('created-during-refresh', '');
      const imported = makeSession('imported-by-refresh', '');
      useAppStore.setState({ sessionsByServer: { local: [removed, started] } });

      let respond!: (sessions: SessionSummary[]) => void;
      listSessions.mockImplementation(() => new Promise((resolve) => { respond = resolve; }));
      const request = useAppStore.getState()[refresh]('local');
      emit(1, 'session.deleted', removed.session_id, {});
      emit(2, 'session.created', created.session_id, { session: created });
      emit(3, 'turn.started', started.session_id, { turn_id: 'live', user_message: 'Started' });
      await vi.waitFor(() => expect(useAppStore.getState().servers[0].lastAckedSeq).toBe(3));

      respond([removed, started, imported]);
      await request;
      expect(useAppStore.getState().sessionsByServer.local).toMatchObject([
        { session_id: created.session_id },
        { session_id: started.session_id, status: 'running' },
        { session_id: imported.session_id },
      ]);
    }
  );

  it('awaits activateSession strictly before calling getSessionEvents/Activity/Commands', async () => {
    const callOrder: string[] = [];
    let releaseActivate!: () => void;

    vi.spyOn(bridgeClient, 'activateSession').mockImplementation(
      () =>
        new Promise((resolve) => {
          callOrder.push('activateSession:start');
          releaseActivate = () => {
            callOrder.push('activateSession:end');
            resolve({
              session: makeSession('child_1', 'proj_a'),
              session_id: 'child_1',
              config: { config_options: [], modes: [], current_mode_id: 'default' },
              available_commands: [{ name: 'compact', description: 'Compact' }],
            });
          };
        })
    );

    vi.spyOn(bridgeClient, 'getSessionEvents').mockImplementation(async () => {
      callOrder.push('getSessionEvents');
      return {
        events: [
          {
            seq: 1,
            ts: '2026-12-01T10:00:00Z',
            session_id: 'child_1',
            type: 'turn.started',
            payload: { turn_id: 't1', user_message: 'Child prompt' },
          },
        ],
        latest_seq: 1,
      };
    });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockImplementation(async () => {
      callOrder.push('getSessionActivity');
      return { activity: null, queued_prompts: [] };
    });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockImplementation(async () => {
      callOrder.push('getSessionCommands');
      return [];
    });

    const pending = useAppStore.getState().selectSession('local', 'child_1', {
      asChildOf: { serverId: 'local', sessionId: 'parent_1', title: 'Parent' },
      title: '@worker',
      role: 'worker',
    });

    // Give microtasks a chance to run — events/activity/commands MUST NOT start yet
    await Promise.resolve();
    expect(callOrder).toEqual(['activateSession:start']);

    releaseActivate();
    await pending;

    expect(callOrder[0]).toBe('activateSession:start');
    expect(callOrder[1]).toBe('activateSession:end');
    expect(callOrder.slice(2).sort()).toEqual([
      'getSessionActivity',
      'getSessionCommands',
      'getSessionEvents',
    ]);
    expect(useAppStore.getState().chatItemsBySession['local::child_1']).toHaveLength(1);
  });

  it('clears stale right-pane state on selectServer and auto-selects fetched session after refresh', async () => {
    useAppStore.setState({
      rightPaneOpen: true,
      gitStatus: {
        branch: 'local-branch',
        ahead: 1,
        behind: 0,
        staged: [],
        unstaged: [],
        untracked: [],
        total_additions: 5,
        total_deletions: 1,
      },
      diffFiles: [
        {
          path: 'local.ts',
          oldPath: null,
          status: 'M',
          additions: 5,
          deletions: 1,
          hunks: [],
          rawPatch: '',
        },
      ],
      selectedDiffPath: 'local.ts',
      gitLog: [{ hash: 'abc', short_hash: 'abc', author: 'dev', date: '1m', message: 'local commit' }],
      fileTreeByPath: { '': [{ name: 'local.ts', path: 'local.ts', is_dir: false, size: 10, modified_at: '' }] },
      workspaceFileIndex: ['local.ts'],
      currentTreePath: 'src',
      selectedFile: {
        project_id: 'proj_local',
        path: 'local.ts',
        content: 'local',
        is_binary: false,
        truncated: false,
        size: 5,
        language: 'ts',
        message: '',
      },
    });

    const remoteProj: ProjectSummary = {
      id: 'proj_remote',
      name: 'remote-repo',
      path: '/home/dev/remote-repo',
      git_branch: 'main',
      dirty_count: 0,
      active_sessions: 0,
    };
    const remoteSess = makeSession('remote_sess_1', 'proj_remote');

    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: {
        server_name: 'ubuntu-gpu',
        bridge_version: '1.1.0',
        agy_version: '1.5.21',
        auth_status: 'authenticated',
        agy_ready: true,
        latest_seq: 10,
        active_task_count: 0,
        pending_permission_count: 0,
      },
      latencyMs: 12,
    });
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([remoteProj]);
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([remoteSess]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: remoteSess,
      session_id: remoteSess.session_id,
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({ events: [], latest_seq: 10 });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({ activity: null, queued_prompts: [] });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getGitStatus').mockResolvedValue({
      branch: 'main',
      ahead: 0,
      behind: 0,
      staged: [],
      unstaged: [],
      untracked: [],
      total_additions: 0,
      total_deletions: 0,
    });
    vi.spyOn(bridgeClient, 'getGitDiff').mockResolvedValue({ path: '', staged: false, diff: '' });
    vi.spyOn(bridgeClient, 'getGitLog').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getProjectTree').mockResolvedValue({
      project_id: 'proj_remote',
      path: '',
      entries: [{ name: 'remote.py', path: 'remote.py', is_dir: false, size: 42, modified_at: '' }],
    });

    await useAppStore.getState().selectServer('remote_1');

    const st = useAppStore.getState();
    expect(st.activeServerId).toBe('remote_1');
    expect(st.activeSessionId).toBe('remote_sess_1');
    expect(st.selectedFile).toBeNull();
    expect(st.selectedDiffPath).toBeNull();
    expect(st.currentTreePath).toBe('');
    expect(st.gitStatus?.branch).toBe('main');
    expect(st.workspaceFileIndex).toEqual(['remote.py']);
  });

  it('uses selectedProjectFilter in loadTreePath and openProjectFile when session has no project_id', async () => {
    const projects: ProjectSummary[] = [
      { id: 'proj_1', name: 'first', path: 'C:\\dev\\first', git_branch: 'main', dirty_count: 0, active_sessions: 0 },
      { id: 'proj_2', name: 'second', path: 'C:\\dev\\second', git_branch: 'dev', dirty_count: 0, active_sessions: 0 },
    ];
    useAppStore.setState({
      projectsByServer: { local: projects },
      sessionsByServer: { local: [makeSession('cli_sess', '')] },
      activeSessionId: 'cli_sess',
      selectedProjectFilter: 'proj_2',
    });

    const treeSpy = vi.spyOn(bridgeClient, 'getProjectTree').mockResolvedValue({
      project_id: 'proj_2',
      path: 'src',
      entries: [{ name: 'index.ts', path: 'src/index.ts', is_dir: false, size: 100, modified_at: '' }],
    });
    const fileSpy = vi.spyOn(bridgeClient, 'getProjectFile').mockResolvedValue({
      project_id: 'proj_2',
      path: 'src/index.ts',
      content: 'export {}',
      is_binary: false,
      truncated: false,
      size: 9,
      language: 'ts',
      message: '',
    });

    await useAppStore.getState().loadTreePath('src');
    await useAppStore.getState().openProjectFile('src/index.ts');

    expect(treeSpy).toHaveBeenCalledWith(expect.objectContaining({ id: 'local' }), 'proj_2', 'src');
    expect(fileSpy).toHaveBeenCalledWith(expect.objectContaining({ id: 'local' }), 'proj_2', 'src/index.ts');
  });

  it('auto-reconnects after WS error (unreachable) and non-auth refreshServer failures', async () => {
    vi.useFakeTimers();
    try {
      let wsStateHandler: ((p: tauri.BridgeWsStatePayload) => void) | undefined;
      vi.spyOn(tauri, 'onBridgeWsEvent').mockResolvedValue(() => {});
      vi.spyOn(tauri, 'onBridgeWsState').mockImplementation(async (cb) => {
        wsStateHandler = cb;
        return () => {};
      });
      vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
      vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
      vi.spyOn(tauri, 'getAppPreferences').mockResolvedValue({
        close_to_tray: true,
        launch_at_login: false,
        theme: 'light',
      });
      vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
        status: 'running',
        local_url: 'http://127.0.0.1:18787',
        remote_url: 'http://100.64.18.42:8787',
        token: 'tok_local',
        server_name: 'PC',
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

      const infoSpy = vi
        .spyOn(bridgeClient, 'getInfo')
        .mockRejectedValueOnce(new Error('ECONNREFUSED'))
        .mockResolvedValue({
          info: {
            server_name: 'PC',
            bridge_version: '1.1.0',
            agy_version: '1.5.21',
            auth_status: 'authenticated',
            agy_ready: true,
            latest_seq: 1,
            active_task_count: 0,
            pending_permission_count: 0,
          },
          latencyMs: 2,
        });
      vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
      vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
      vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
      vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);

      window.history.replaceState({}, '', '/');
      await useAppStore.getState().initialize();

      // 1. Non-auth failure in refreshServer during boot marked unreachable & scheduled retry
      expect(useAppStore.getState().servers[0].connectionState).toBe('unreachable');
      expect(infoSpy).toHaveBeenCalledTimes(1);

      await vi.advanceTimersByTimeAsync(4100);
      expect(infoSpy).toHaveBeenCalledTimes(2);
      expect(useAppStore.getState().servers[0].connectionState).toBe('connected');

      // 2. Rust bridge-ws-state { state: 'error' } maps to 'unreachable' and schedules retry
      expect(wsStateHandler).toBeDefined();
      wsStateHandler?.({ server_id: 'local', state: 'error', error: 'tcp reset' });
      expect(useAppStore.getState().servers[0].connectionState).toBe('unreachable');

      await vi.advanceTimersByTimeAsync(4100);
      expect(infoSpy).toHaveBeenCalledTimes(3);
      expect(useAppStore.getState().servers[0].connectionState).toBe('connected');
    } finally {
      vi.useRealTimers();
    }
  });

  it('auto-creates a session with draft workspace/sandbox/additional_dirs, uploads deferred attachments, and sends prompt when activeSessionId is null', async () => {
    const projects: ProjectSummary[] = [
      { id: 'proj_a', name: 'alpha', path: 'C:\\dev\\alpha', git_branch: 'main', dirty_count: 0, active_sessions: 0 },
      { id: 'proj_b', name: 'beta', path: 'C:\\dev\\beta', git_branch: 'dev', dirty_count: 1, active_sessions: 0 },
    ];
    useAppStore.setState({
      projectsByServer: { local: projects },
      activeSessionId: null,
      draftProjectId: 'proj_b',
      draftSandbox: true,
      draftAdditionalDirs: ['C:\\dev\\shared-lib'],
    });

    const createdSess = makeSession('sess_auto_1', 'proj_b');
    createdSess.pool = 'sandbox';

    const callOrder: string[] = [];
    const createSpy = vi.spyOn(bridgeClient, 'createSession').mockImplementation(async (_t, input) => {
      callOrder.push(`create:${input.project_id}:${input.sandbox}:${(input.additional_dirs ?? []).join(',')}`);
      return {
        session: createdSess,
        session_id: 'sess_auto_1',
        config: { config_options: [], modes: [], current_mode_id: 'default' },
        available_commands: [],
      };
    });
    const uploadSpy = vi.spyOn(bridgeClient, 'uploadAttachment').mockImplementation(async (_t, sid, input) => {
      callOrder.push(`upload:${sid}:${input.filename}`);
      return {
        attachment_id: 'att_server_1',
        kind: 'file',
        filename: input.filename,
        mime_type: input.mimeType,
        size: 12,
      };
    });
    const sendSpy = vi.spyOn(bridgeClient, 'sendPrompt').mockImplementation(async (_t, sid, input) => {
      callOrder.push(`send:${sid}:${input.text}:${(input.attachment_ids ?? []).join(',')}`);
      return { turn_id: 'turn_auto_1', queue_id: '', accepted: true, queued: false, position: 0 };
    });

    // Stage file in zero-session draft mode -> deferred without uploading yet
    const sampleFile = new File(['hello world!'], 'notes.txt', { type: 'text/plain' });
    await useAppStore.getState().stageFiles([sampleFile]);
    expect(uploadSpy).not.toHaveBeenCalled();
    expect(useAppStore.getState().stagedAttachments).toHaveLength(1);
    expect(useAppStore.getState().stagedAttachments[0].uploadState).toBe('staged');

    // Sending prompt auto-creates session -> uploads staged file -> sends prompt
    const ok = await useAppStore.getState().sendPrompt('Ship it!');
    expect(ok).toBe(true);
    expect(createSpy).toHaveBeenCalledTimes(1);
    expect(uploadSpy).toHaveBeenCalledTimes(1);
    expect(sendSpy).toHaveBeenCalledTimes(1);
    expect(callOrder).toEqual([
      'create:proj_b:true:C:\\dev\\shared-lib',
      'upload:sess_auto_1:notes.txt',
      'send:sess_auto_1:Ship it!:att_server_1',
    ]);
    expect(useAppStore.getState().activeSessionId).toBe('sess_auto_1');
    expect(useAppStore.getState().stagedAttachments).toHaveLength(0);
    expect(useAppStore.getState().lastProjectByServer['local']).toBe('proj_b');
    expect(JSON.parse(window.localStorage.getItem(LAST_PROJECT_STORAGE_KEY) || '{}')).toEqual({
      local: 'proj_b',
    });

    // Switch to draft + No Project -> creates projectless session with project_id: ""
    useAppStore.getState().startNewDraft();
    expect(useAppStore.getState().activeSessionId).toBeNull();
    expect(useAppStore.getState().draftProjectId).toBe('proj_b');

    useAppStore.getState().setDraftProjectId(PROJECT_FILTER_NONE);
    const noProjSess = makeSession('sess_noproj_2', '');
    createSpy.mockResolvedValueOnce({
      session: noProjSess,
      session_id: 'sess_noproj_2',
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });

    const okNoProj = await useAppStore.getState().sendPrompt('Quick general question');
    expect(okNoProj).toBe(true);
    expect(createSpy).toHaveBeenLastCalledWith(
      expect.objectContaining({ id: 'local' }),
      expect.objectContaining({ project_id: '', sandbox: false })
    );
    expect(useAppStore.getState().lastProjectByServer['local']).toBe(PROJECT_FILTER_NONE);
    expect(JSON.parse(window.localStorage.getItem(LAST_PROJECT_STORAGE_KEY) || '{}')).toEqual({
      local: PROJECT_FILTER_NONE,
    });
  });

  it('persists and restores last active conversation project (including No Project) across reloads', () => {
    const projects: ProjectSummary[] = [
      { id: 'proj_1', name: 'one', path: 'C:\\dev\\one', git_branch: 'main', dirty_count: 0, active_sessions: 0 },
      { id: 'proj_2', name: 'two', path: 'C:\\dev\\two', git_branch: 'main', dirty_count: 0, active_sessions: 0 },
    ];
    const older = { ...makeSession('s_old', 'proj_1'), updated_at: '2026-12-01T08:00:00Z' };
    const newer = { ...makeSession('s_new', 'proj_2'), updated_at: '2026-12-01T12:00:00Z' };

    // 1. Persisted project wins if it still exists
    expect(resolveDefaultDraftProjectId('local', projects, [older, newer], { local: 'proj_1' })).toBe('proj_1');
    // 2. Persisted No Project is respected even when workspaces & sessions exist
    expect(
      resolveDefaultDraftProjectId('local', projects, [older, newer], { local: PROJECT_FILTER_NONE })
    ).toBe(PROJECT_FILTER_NONE);
    // 3. Stale/deleted persisted project falls back to most recently updated session
    expect(resolveDefaultDraftProjectId('local', projects, [older, newer], { local: 'deleted_proj' })).toBe(
      'proj_2'
    );
    // 4. Most recent projectless session resolves to No Project
    const newestNoProj = { ...makeSession('s_np', ''), updated_at: '2026-12-01T15:00:00Z' };
    expect(resolveDefaultDraftProjectId('local', projects, [older, newestNoProj], {})).toBe(
      PROJECT_FILTER_NONE
    );
    // 5. No sessions -> first workspace; no workspaces -> No Project
    expect(resolveDefaultDraftProjectId('local', projects, [], {})).toBe('proj_1');
    expect(resolveDefaultDraftProjectId('local', [], [], {})).toBe(PROJECT_FILTER_NONE);
  });

  it('fetches listProjects strictly after listSessions on refreshServer and re-syncs when agy_ready turns true or snapshot references new project_id', async () => {
    const order: string[] = [];
    let discoveredProjects: ProjectSummary[] = [];

    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: {
        server_name: 'PC',
        bridge_version: '1.1.0',
        agy_version: '1.5.21',
        auth_status: 'authenticated',
        agy_ready: false,
        latest_seq: 1,
        active_task_count: 0,
        pending_permission_count: 0,
      },
      latencyMs: 3,
    });
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);

    vi.spyOn(bridgeClient, 'listSessions').mockImplementation(async (_t, opts) => {
      order.push(opts?.sync ? 'listSessions:sync' : 'listSessions');
      if (opts?.sync) {
        discoveredProjects = [
          {
            id: 'proj_discovered',
            name: 'agy-mobile',
            path: 'C:\\Users\\Rinyi\\Documents\\agy-mobile',
            git_branch: 'main',
            dirty_count: 0,
            active_sessions: 1,
          },
        ];
        return [makeSession('sess_discovered_1', 'proj_discovered')];
      }
      // Initial refresh while agy_ready=false returns empty
      return [];
    });

    vi.spyOn(bridgeClient, 'listProjects').mockImplementation(async () => {
      order.push('listProjects');
      return discoveredProjects;
    });

    let wsEventHandler: ((p: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      wsEventHandler = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onBridgeWsState').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'getAppPreferences').mockResolvedValue({
      close_to_tray: true,
      launch_at_login: false,
      theme: 'light',
    });
    vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
      status: 'running',
      local_url: 'http://127.0.0.1:18787',
      remote_url: 'http://100.64.18.42:8787',
      token: 'tok_local',
      server_name: 'PC',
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

    window.history.replaceState({}, '', '/');
    await useAppStore.getState().initialize();

    // 1. Initial refreshServer ran listSessions BEFORE listProjects
    expect(order).toEqual(['listSessions', 'listProjects']);
    expect(useAppStore.getState().projectsByServer['local']).toEqual([]);
    expect(useAppStore.getState().activeSessionId).toBeNull();
    expect(useAppStore.getState().draftProjectId).toBe(PROJECT_FILTER_NONE);

    // 2. When server.status transitions agy_ready false -> true, store auto-syncs sessions -> projects
    wsEventHandler?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 2,
        ts: '2026-12-01T10:00:05Z',
        session_id: '',
        type: 'server.status',
        payload: { agy_ready: true, auth_status: 'authenticated' },
      }),
    });

    await vi.waitFor(() => {
      expect(useAppStore.getState().projectsByServer['local']).toHaveLength(1);
    });
    expect(order).toEqual(['listSessions', 'listProjects', 'listSessions:sync', 'listProjects']);
    expect(useAppStore.getState().sessionsByServer['local']).toHaveLength(1);
    expect(useAppStore.getState().draftProjectId).toBe('proj_discovered');

    // 3. When sync.snapshot introduces a session with an unknown project_id, store refreshes projects automatically
    discoveredProjects = [
      ...discoveredProjects,
      {
        id: 'proj_brand_new',
        name: 'new-repo',
        path: 'C:\\dev\\new-repo',
        git_branch: 'main',
        dirty_count: 0,
        active_sessions: 0,
      },
    ];
    wsEventHandler?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 3,
        ts: '2026-12-01T10:00:10Z',
        session_id: '',
        type: 'sync.snapshot',
        payload: {
          latest_seq: 3,
          sessions_summary: [
            makeSession('sess_discovered_1', 'proj_discovered'),
            makeSession('sess_new_2', 'proj_brand_new'),
          ],
        },
      }),
    });

    await vi.waitFor(() => {
      expect(useAppStore.getState().projectsByServer['local']).toHaveLength(2);
    });
  });

  it('prefers authoritative /activity over stale event replay in selectSession and refreshes activity for projectless sessions in refreshRightPane', async () => {
    const staleSwarm = {
      subagents: [],
      swarm: {
        active: true,
        title: 'Old Swarm',
        goal_title: '',
        goal_line: '',
        members: [
          {
            name: 'worker-a',
            role: 'worker',
            model: 'gemini-2.5-pro',
            state: 'working',
            task: 'stale task',
            last_post_seq: 1,
            last_post_time: '5m ago',
            conversation_id: '', // stale missing ID from old event replay
          },
        ],
        threads: [],
        messages: [],
        board_head: 1,
        updated_at: '2026-12-01T10:00:00Z',
      },
      updated_at: '2026-12-01T10:00:00Z',
    };

    const authoritativeSwarm = {
      subagents: [],
      swarm: {
        active: false,
        title: 'Settled Swarm',
        goal_title: '',
        goal_line: '',
        members: [
          {
            name: 'worker-a',
            role: 'worker',
            model: 'gemini-2.5-pro',
            state: 'killed',
            task: 'finished task',
            last_post_seq: 9,
            last_post_time: '1m ago',
            conversation_id: 'conv_worker_a_hist',
          },
        ],
        threads: [],
        messages: [],
        board_head: 9,
        updated_at: '2026-12-01T10:05:00Z',
      },
      updated_at: '2026-12-01T10:05:00Z',
    };

    const projectlessSession = makeSession('sess_noproj_swarm', '');
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: projectlessSession,
      session_id: projectlessSession.session_id,
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({
      events: [
        {
          seq: 1,
          ts: '2026-12-01T10:00:00Z',
          session_id: projectlessSession.session_id,
          type: 'session.update',
          payload: { kind: 'agent_activity_update', activity: staleSwarm },
        },
      ],
      latest_seq: 1,
    });
    const actSpy = vi
      .spyOn(bridgeClient, 'getSessionActivity')
      .mockResolvedValueOnce({ activity: authoritativeSwarm, queued_prompts: [] })
      .mockResolvedValueOnce({
        activity: {
          ...authoritativeSwarm,
          swarm: { ...authoritativeSwarm.swarm, title: 'Refreshed Projectless Swarm' },
        },
        queued_prompts: [],
      });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);

    await useAppStore.getState().selectSession('local', projectlessSession.session_id);

    const key = `local::${projectlessSession.session_id}`;
    expect(useAppStore.getState().activityBySession[key]?.swarm?.title).toBe('Settled Swarm');
    expect(
      useAppStore.getState().activityBySession[key]?.swarm?.members[0].conversation_id
    ).toBe('conv_worker_a_hist');

    // Now verify refreshRightPane STILL refreshes /activity when projectId is empty!
    useAppStore.setState({ projectsByServer: { local: [] }, rightPaneOpen: true });
    await useAppStore.getState().refreshRightPane();
    expect(actSpy).toHaveBeenCalledTimes(2);
    expect(useAppStore.getState().activityBySession[key]?.swarm?.title).toBe(
      'Refreshed Projectless Swarm'
    );
  });

  it('infers image kind & MIME from extension in stageFiles and supports Allow-All session & global toggles', async () => {
    const createUrlSpy = vi.fn().mockReturnValue('blob:mock-preview-1');
    const revokeUrlSpy = vi.fn();
    const origCreate = URL.createObjectURL;
    const origRevoke = URL.revokeObjectURL;
    URL.createObjectURL = createUrlSpy;
    URL.revokeObjectURL = revokeUrlSpy;

    try {
      // 1. Draft mode staging with empty file.type -> infers image/png + thumbnail previewUrl
      const typelessPng = new File([new Uint8Array([1, 2, 3, 4])], 'clip.png', { type: '' });
      await useAppStore.getState().stageFiles([typelessPng]);
      const staged = useAppStore.getState().stagedAttachments;
      expect(staged).toHaveLength(1);
      expect(staged[0].kind).toBe('image');
      expect(staged[0].mimeType).toBe('image/png');
      expect(staged[0].previewUrl).toBe('blob:mock-preview-1');
      expect(staged[0].uploadState).toBe('staged');

      useAppStore.getState().removeStagedAttachment(staged[0].localId);
      expect(revokeUrlSpy).toHaveBeenCalledWith('blob:mock-preview-1');

      // 2. Allow All in Session & Global Auto-Approve clear pending permissions
      const sess = makeSession('sess_perm_1', 'proj_1');
      useAppStore.setState({
        sessionsByServer: { local: [sess] },
        activeSessionId: 'sess_perm_1',
        pendingPermissions: [
          {
            req_id: 'p1',
            session_id: 'sess_perm_1',
            server_id: 'local',
            tool_name: 'run_command',
            title: 'Run build',
            summary: 'Run build',
            command_or_path: 'npm run build',
            diff_preview: null,
            risk_level: 'high',
            options: [{ option_id: 'allow_once', label: 'Allow', kind: 'allow_once' }],
            created_at: '',
          },
        ],
      });

      const patchSpy = vi.spyOn(bridgeClient, 'patchSessionConfig').mockResolvedValue({
        session: { ...sess, mode: 'bypass', auto_approve_all: true },
        session_id: 'sess_perm_1',
        config: { config_options: [], modes: [], current_mode_id: 'bypass', auto_approve_all: true },
        available_commands: [],
      });

      await useAppStore.getState().allowAllInSession('local', 'sess_perm_1');
      expect(patchSpy).toHaveBeenCalledWith(
        expect.objectContaining({ id: 'local' }),
        'sess_perm_1',
        { mode: 'bypass', auto_approve_all: true }
      );
      expect(useAppStore.getState().pendingPermissions).toHaveLength(0);
      expect(useAppStore.getState().sessionsByServer['local'][0].auto_approve_all).toBe(true);

      const sysPermSpy = vi
        .spyOn(bridgeClient, 'setSystemPermissions')
        .mockResolvedValue({ auto_approve_all: true });
      await useAppStore.getState().setGlobalAutoApproveAll(true);
      expect(sysPermSpy).toHaveBeenCalledWith(expect.objectContaining({ id: 'local' }), {
        auto_approve_all: true,
      });
      expect(useAppStore.getState().globalAutoApproveByServer['local']).toBe(true);
    } finally {
      URL.createObjectURL = origCreate;
      URL.revokeObjectURL = origRevoke;
    }
  });

  it('defaults mid-run steering to mode=auto, dispatches queued prompt immediately, and handles cancel-to-draft', async () => {
    const runningSess: SessionSummary = { ...makeSession('sess_steer_1', 'proj_1'), status: 'running' };
    useAppStore.setState({
      sessionsByServer: { local: [runningSess] },
      activeSessionId: 'sess_steer_1',
      queuedPromptsBySession: {
        'local::sess_steer_1': [
          {
            queue_id: 'q_stuck',
            session_id: 'sess_steer_1',
            text: 'Immediate follow-up',
            attachments: [],
            position: 1,
            created_at: '2026-12-01T10:00:00Z',
          },
        ],
      },
    });

    const sendSpy = vi.spyOn(bridgeClient, 'sendPrompt').mockResolvedValue({
      turn_id: 't_steer',
      queue_id: '',
      accepted: true,
      queued: false,
      steered: true,
      position: 0,
    });
    await useAppStore.getState().sendPrompt('Steer right now!');
    expect(sendSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'local' }),
      'sess_steer_1',
      expect.objectContaining({ text: 'Steer right now!', mode: 'auto' })
    );

    const sendNowSpy = vi.spyOn(bridgeClient, 'sendQueuedPromptNow').mockResolvedValue({
      turn_id: 't_now',
      queue_id: '',
      accepted: true,
      queued: false,
      position: 0,
    });
    await useAppStore.getState().sendQueuedPromptNow('q_stuck');
    expect(sendNowSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'local' }),
      'sess_steer_1',
      'q_stuck'
    );
    expect(useAppStore.getState().queuedPromptsBySession['local::sess_steer_1']).toEqual([]);

    const cancelSpy = vi.spyOn(bridgeClient, 'cancelTurn').mockResolvedValue({
      cancelled: true,
      last_user_message: 'Restore me into composer',
    });
    await useAppStore.getState().cancelActiveTurn({ restoreToDraft: true });
    expect(cancelSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'local' }),
      'sess_steer_1',
      { clear_queue: false, dispatch_queued: true }
    );
    expect(useAppStore.getState().composerDraftText).toBe('Restore me into composer');
  });

  it('supports live Stage 2 Rewind, Fork + Branches, /btw side-question, and WS session_status parked + session.rewound', async () => {
    let wsEventHandler: ((p: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      wsEventHandler = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onBridgeWsState').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'getAppPreferences').mockResolvedValue({
      close_to_tray: true,
      launch_at_login: false,
      theme: 'light',
    });
    vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
      status: 'running',
      local_url: 'http://127.0.0.1:18787',
      remote_url: 'http://100.64.18.42:8787',
      token: 'tok_local',
      server_name: 'PC',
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

    const mainSess: SessionSummary = { ...makeSession('sess_main', 'proj_1'), status: 'running' };
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: {
        server_name: 'PC',
        bridge_version: '1.2.0',
        agy_version: '1.5.21',
        auth_status: 'authenticated',
        agy_ready: true,
        latest_seq: 5,
        active_task_count: 1,
        pending_permission_count: 0,
      },
      latencyMs: 2,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([mainSess]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: mainSess,
      session_id: 'sess_main',
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    const eventsSpy = vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({
      events: [
        {
          seq: 1,
          ts: '2026-12-01T10:00:00Z',
          session_id: 'sess_main',
          type: 'turn.started',
          payload: { turn_id: 't1', user_message: 'Original prompt' },
        },
        {
          seq: 2,
          ts: '2026-12-01T10:00:01Z',
          session_id: 'sess_main',
          type: 'session.update',
          payload: { kind: 'tool_call', tool_call_id: 'tc_wait', tool_name: 'swarm_wait', title: 'swarm_wait' },
        },
      ],
      latest_seq: 2,
    });
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({ activity: null, queued_prompts: [] });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
    const branchesSpy = vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
      root_session_id: 'sess_main',
      current_session_id: 'sess_main',
      branches: [mainSess],
    });

    window.history.replaceState({}, '', '/');
    await useAppStore.getState().initialize();

    // 1. /btw intercepts cleanly even while session is running (does not call sendPrompt)
    const sendPromptSpy = vi.spyOn(bridgeClient, 'sendPrompt');
    const btwSpy = vi.spyOn(bridgeClient, 'askSessionBtw').mockResolvedValue({
      question: 'Which port?',
      answer: 'Port `18787` on loopback.',
      duration_ms: 310,
    });
    const okBtw = await useAppStore.getState().sendPrompt('/btw Which port?');
    expect(okBtw).toBe(true);
    expect(sendPromptSpy).not.toHaveBeenCalled();
    expect(btwSpy).toHaveBeenCalledWith(expect.objectContaining({ id: 'local' }), 'sess_main', 'Which port?');
    await vi.waitFor(() => {
      expect(useAppStore.getState().btwCard?.status).toBe('done');
    });
    expect(useAppStore.getState().btwCard?.answer).toContain('18787');

    // 2. WS session.update { kind: 'session_status', status: 'idle', parked_waiting_subagents: true }
    // settles session to idle, clears dangling tool spinner, and sets tray running_count = 0
    const traySpy = vi.spyOn(tauri, 'updateTrayBadge');
    wsEventHandler?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 3,
        ts: '2026-12-01T10:00:02Z',
        session_id: 'sess_main',
        type: 'session.update',
        payload: {
          kind: 'session_status',
          status: 'idle',
          parked_waiting_subagents: true,
        },
      }),
    });
    await vi.waitFor(() => {
      expect(useAppStore.getState().parkedBySession['local::sess_main']).toBe(true);
    });
    expect(useAppStore.getState().sessionsByServer['local'][0].status).toBe('idle');
    const settledTool = (useAppStore.getState().chatItemsBySession['local::sess_main'] ?? []).find(
      (i) => i.kind === 'tool_call'
    );
    expect(settledTool?.kind === 'tool_call' && settledTool.status).toBe('completed');
    expect(traySpy).toHaveBeenLastCalledWith({ running_count: 0, pending_permissions: 0 });

    // 3. Rewind session -> calls POST /rewind, reloads events, restores text into composer
    const rewindSpy = vi.spyOn(bridgeClient, 'rewindSession').mockResolvedValue({
      session: { ...mainSess, status: 'idle' },
      rewound_to_seq: 1,
      restored_text: 'Original prompt',
    });
    eventsSpy.mockResolvedValueOnce({ events: [], latest_seq: 0 });
    const rewound = await useAppStore.getState().rewindSession(1);
    expect(rewound).toBe(true);
    expect(rewindSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'local' }),
      'sess_main',
      { target_seq: 1 }
    );
    expect(useAppStore.getState().composerDraftText).toBe('Original prompt');

    // 4. WS session.rewound triggers reloadSessionEvents
    const callsBeforeWsRewind = eventsSpy.mock.calls.length;
    eventsSpy.mockResolvedValueOnce({ events: [], latest_seq: 0 });
    wsEventHandler?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 4,
        ts: '2026-12-01T10:00:05Z',
        session_id: 'sess_main',
        type: 'session.rewound',
        payload: { target_seq: 1, restored_text: 'Original prompt' },
      }),
    });
    await vi.waitFor(() => {
      expect(eventsSpy.mock.calls.length).toBeGreaterThan(callsBeforeWsRewind);
    });

    // 5. Fork session -> calls POST /fork, selects forked branch, and populates branchesBySession
    const forkedSess: SessionSummary = {
      ...makeSession('sess_fork_1', 'proj_1'),
      parent_session_id: 'sess_main',
      branch_from_seq: 1,
      branch_label: 'Alt approach',
    };
    const forkSpy = vi.spyOn(bridgeClient, 'forkSession').mockResolvedValue({
      session: forkedSess,
      branch_from_seq: 1,
    });
    branchesSpy.mockResolvedValue({
      root_session_id: 'sess_main',
      current_session_id: 'sess_fork_1',
      branches: [mainSess, forkedSess],
    });
    const createdBranch = await useAppStore.getState().forkSession({
      upToSeq: 1,
      branchLabel: 'Alt approach',
    });
    expect(forkSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'local' }),
      'sess_main',
      { up_to_seq: 1, branch_label: 'Alt approach' }
    );
    expect(createdBranch?.session_id).toBe('sess_fork_1');
    expect(useAppStore.getState().activeSessionId).toBe('sess_fork_1');
    expect(useAppStore.getState().branchesBySession['local::sess_fork_1']).toHaveLength(2);
  });

  it('persists per-server recent model & thinking intensity and applies model-then-thinking on older bridges with graceful fallback', async () => {
    const modelAndThinkingConfig = (
      currentModel: string,
      currentThinking: string,
      thinkingChoices: { value: string; label: string; description: string }[]
    ) => ({
      config_options: [
        {
          id: 'model',
          name: 'Model',
          category: 'model',
          current_value: currentModel,
          options: [
            { value: 'gemini-4-neon', label: 'Gemini 4 Neon', description: '' },
            { value: 'claude-opus-5-5', label: 'Claude Opus 5.5', description: '' },
          ],
        },
        ...(thinkingChoices.length > 0
          ? [
              {
                id: 'thought_level',
                name: 'Thinking Level',
                category: 'thought_level',
                current_value: currentThinking,
                options: thinkingChoices,
              },
            ]
          : []),
      ],
      modes: [{ id: 'default', name: 'Default', description: '' }],
      current_mode_id: 'default',
    });

    const fullThinking = [
      { value: 'low', label: 'Low', description: '' },
      { value: 'medium', label: 'Medium', description: '' },
      { value: 'high', label: 'High', description: '' },
      { value: 'xhigh', label: 'Extra', description: '' },
    ];
    const opusThinking = [
      { value: 'low', label: 'Low', description: '' },
      { value: 'medium', label: 'Medium', description: '' },
      { value: 'high', label: 'High', description: '' },
    ];

    // 1. User changes model & thinking on active session -> persisted in localStorage per server.
    const existingSess = makeSession('sess_1', 'proj_1');
    useAppStore.setState({
      activeServerId: 'remote_1',
      activeSessionId: 'sess_1',
      sessionsByServer: { remote_1: [existingSess] },
    });

    const patchSpy = vi
      .spyOn(bridgeClient, 'patchSessionConfig')
      .mockResolvedValueOnce({
        session: { ...existingSess, model: 'claude-opus-5-5', thinking_level: 'low' },
        session_id: 'sess_1',
        config: modelAndThinkingConfig('claude-opus-5-5', 'low', opusThinking),
        available_commands: [],
      });

    await useAppStore.getState().patchActiveSessionConfig({
      model: 'claude-opus-5-5',
      thinking_level: 'low',
    });

    expect(useAppStore.getState().lastModelConfigByServer['remote_1']).toEqual({
      model: 'claude-opus-5-5',
      thinking_level: 'low',
    });
    expect(loadLastModelConfigByServer()['remote_1']).toEqual({
      model: 'claude-opus-5-5',
      thinking_level: 'low',
    });
    expect(window.localStorage.getItem(LAST_MODEL_CONFIG_STORAGE_KEY)).toContain('claude-opus-5-5');

    // 2. Older remote bridge ignores model/thinking on POST /sessions and returns ACP default (gemini-4-neon / high).
    // Desktop MUST apply model first, inspect refreshed config_options, then apply thinking_level second!
    patchSpy.mockReset();
    const createSpy = vi.spyOn(bridgeClient, 'createSession').mockResolvedValueOnce({
      session: { ...makeSession('sess_old_bridge', 'proj_1'), model: 'gemini-4-neon', thinking_level: 'high' },
      session_id: 'sess_old_bridge',
      config: modelAndThinkingConfig('gemini-4-neon', 'high', fullThinking),
      available_commands: [],
    });
    patchSpy
      .mockResolvedValueOnce({
        session: { ...makeSession('sess_old_bridge', 'proj_1'), model: 'claude-opus-5-5', thinking_level: 'medium' },
        session_id: 'sess_old_bridge',
        config: modelAndThinkingConfig('claude-opus-5-5', 'medium', opusThinking),
        available_commands: [],
      })
      .mockResolvedValueOnce({
        session: { ...makeSession('sess_old_bridge', 'proj_1'), model: 'claude-opus-5-5', thinking_level: 'low' },
        session_id: 'sess_old_bridge',
        config: modelAndThinkingConfig('claude-opus-5-5', 'low', opusThinking),
        available_commands: [],
      });

    const created1 = await useAppStore.getState().createSession({ projectId: 'proj_1' });
    expect(created1?.model).toBe('claude-opus-5-5');
    expect(created1?.thinking_level).toBe('low');
    expect(createSpy).toHaveBeenCalledWith(
      expect.objectContaining({ id: 'remote_1' }),
      expect.objectContaining({
        project_id: 'proj_1',
        model: 'claude-opus-5-5',
        thinking_level: 'low',
      })
    );
    expect(patchSpy).toHaveBeenCalledTimes(2);
    expect(patchSpy.mock.calls[0][2]).toEqual({ model: 'claude-opus-5-5' });
    expect(patchSpy.mock.calls[1][2]).toEqual({ thinking_level: 'low' });

    // 3. Updated bridge ALREADY applied recent model & thinking in POST /sessions -> ZERO redundant PATCH calls!
    patchSpy.mockReset();
    createSpy.mockResolvedValueOnce({
      session: { ...makeSession('sess_new_bridge', 'proj_1'), model: 'claude-opus-5-5', thinking_level: 'low' },
      session_id: 'sess_new_bridge',
      config: modelAndThinkingConfig('claude-opus-5-5', 'low', opusThinking),
      available_commands: [],
    });
    const created2 = await useAppStore.getState().createSession({ projectId: 'proj_1' });
    expect(created2?.model).toBe('claude-opus-5-5');
    expect(created2?.thinking_level).toBe('low');
    expect(patchSpy).not.toHaveBeenCalled();

    // 4. Unsupported thinking intensity ("xhigh") after switching to claude-opus-5-5 -> gracefully skipped!
    useAppStore.getState().setDraftModelConfig({ model: 'claude-opus-5-5', thinking_level: 'xhigh' });
    patchSpy.mockReset();
    createSpy.mockResolvedValueOnce({
      session: { ...makeSession('sess_fallback', 'proj_1'), model: 'gemini-4-neon', thinking_level: 'high' },
      session_id: 'sess_fallback',
      config: modelAndThinkingConfig('gemini-4-neon', 'high', fullThinking),
      available_commands: [],
    });
    patchSpy.mockResolvedValueOnce({
      session: { ...makeSession('sess_fallback', 'proj_1'), model: 'claude-opus-5-5', thinking_level: 'medium' },
      session_id: 'sess_fallback',
      config: modelAndThinkingConfig('claude-opus-5-5', 'medium', opusThinking),
      available_commands: [],
    });

    const created3 = await useAppStore.getState().createSession({ projectId: 'proj_1' });
    expect(created3?.model).toBe('claude-opus-5-5');
    expect(created3?.thinking_level).toBe('medium');
    expect(patchSpy).toHaveBeenCalledTimes(1);
    expect(patchSpy.mock.calls[0][2]).toEqual({ model: 'claude-opus-5-5' });
  });

  it('syncs info.recent_config on refreshServer without clobbering manual draft selection', async () => {
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: {
        server_name: 'This PC',
        bridge_version: '1.0.0',
        agy_version: '1.5.21',
        auth_status: 'authenticated',
        agy_ready: true,
        latest_seq: 1,
        active_task_count: 0,
        pending_permission_count: 0,
        recent_config: { model: 'gemini-4-carbon', thinking_level: 'high' },
      },
      latencyMs: 3,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);

    await useAppStore.getState().refreshServer('local');
    expect(useAppStore.getState().lastModelConfigByServer['local']).toEqual({
      model: 'gemini-4-carbon',
      thinking_level: 'high',
    });

    // Manual selection in zero-session draft canvas must not be clobbered by a background refreshServer
    useAppStore.getState().setDraftModelConfig({ model: 'claude-opus-5-5', thinking_level: 'low' });
    await useAppStore.getState().refreshServer('local');
    expect(useAppStore.getState().lastModelConfigByServer['local']).toEqual({
      model: 'claude-opus-5-5',
      thinking_level: 'low',
    });
  });

  it('prewarmSession normalizes __none__, bypasses proxy, handles 404/405 without throwing, and rethrows 500', async () => {
    const httpSpy = vi.spyOn(tauri, 'bridgeHttpRequest');
    const target = { id: 'local', baseUrl: 'http://127.0.0.1:18787', token: 'tok_test', bypassProxy: true };

    httpSpy.mockResolvedValueOnce({
      status: 202,
      body: JSON.stringify({ status: 'queued', pool: 'standard', project_id: '' }),
      content_type: 'application/json',
    });
    expect(await bridgeClient.prewarmSession(target, PROJECT_FILTER_NONE, false)).toEqual({});
    expect(httpSpy).toHaveBeenCalledWith({
      method: 'POST',
      url: 'http://127.0.0.1:18787/api/v1/sessions/prewarm',
      token: 'tok_test',
      body: JSON.stringify({ project_id: '', sandbox: false }),
      content_type: 'application/json; charset=utf-8',
      bypass_proxy: true,
    });

    httpSpy.mockResolvedValueOnce({ status: 404, body: 'not found', content_type: 'text/plain' });
    expect(await bridgeClient.prewarmSession(target, 'proj_a', true)).toEqual({ unsupported: true });

    httpSpy.mockResolvedValueOnce({ status: 405, body: 'method not allowed', content_type: 'text/plain' });
    expect(await bridgeClient.prewarmSession(target, 'proj_a', false)).toEqual({ unsupported: true });

    httpSpy.mockResolvedValueOnce({ status: 500, body: 'boom', content_type: 'text/plain' });
    await expect(bridgeClient.prewarmSession(target, 'proj_a', false)).rejects.toThrow('boom');
  });

  it('debounces draft prewarm hints, coalesces rapid changes, normalizes __none__, and ignores demo/offline servers', async () => {
    vi.useFakeTimers();
    try {
      const prewarmSpy = vi.spyOn(bridgeClient, 'prewarmSession').mockResolvedValue({});
      useAppStore.setState({
        projectsByServer: {
          local: [
            { id: 'proj_a', name: 'A', path: 'C:\\a', git_branch: 'main', dirty_count: 0, active_sessions: 0 },
            { id: 'proj_b', name: 'B', path: 'C:\\b', git_branch: 'main', dirty_count: 0, active_sessions: 0 },
          ],
        },
      });

      useAppStore.getState().startNewDraft({ projectId: 'proj_a' });
      vi.advanceTimersByTime(DRAFT_PREWARM_DEBOUNCE_MS - 50);
      useAppStore.getState().setDraftProjectId('proj_b');
      vi.advanceTimersByTime(DRAFT_PREWARM_DEBOUNCE_MS - 50);
      useAppStore.getState().setDraftSandbox(true);
      expect(prewarmSpy).not.toHaveBeenCalled();

      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(1);
      expect(prewarmSpy).toHaveBeenCalledWith(expect.objectContaining({ id: 'local' }), 'proj_b', true);

      // Normalizes PROJECT_FILTER_NONE to ''
      useAppStore.getState().setDraftProjectId(PROJECT_FILTER_NONE);
      useAppStore.getState().setDraftSandbox(false);
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(2);
      expect(prewarmSpy).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'local' }), '', false);

      // Skips offline servers and demo mode
      useAppStore.setState((s) => ({
        servers: s.servers.map((srv) =>
          srv.id === 'local' ? { ...srv, connectionState: 'disconnected' } : srv
        ),
      }));
      useAppStore.getState().setDraftProjectId('proj_a');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(2);

      useAppStore.setState((s) => ({
        demoMode: true,
        servers: s.servers.map((srv) =>
          srv.id === 'local' ? { ...srv, connectionState: 'connected' } : srv
        ),
      }));
      useAppStore.getState().setDraftProjectId('proj_b');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it('cancels pending draft prewarm on sendPrompt and selectSession, memoizes unsupported per server, and swallows transient errors', async () => {
    vi.useFakeTimers();
    try {
      const prewarmSpy = vi.spyOn(bridgeClient, 'prewarmSession').mockResolvedValue({});
      vi.spyOn(bridgeClient, 'createSession').mockResolvedValue({
        session: makeSession('sess_cancel_1', 'proj_a'),
        session_id: 'sess_cancel_1',
        config: { config_options: [], modes: [], current_mode_id: 'default' },
        available_commands: [],
      });
      vi.spyOn(bridgeClient, 'sendPrompt').mockResolvedValue({
        turn_id: 'turn_1', queue_id: '', accepted: true, queued: false, position: 0,
      });
      vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
        session: makeSession('sess_existing', 'proj_a'),
        session_id: 'sess_existing',
        config: { config_options: [], modes: [], current_mode_id: 'default' },
        available_commands: [],
      });
      vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({ events: [], latest_seq: 0 });
      vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({ activity: null, queued_prompts: [] });
      vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
      vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
        root_session_id: 'sess_existing', current_session_id: 'sess_existing', branches: [],
      });

      // Cancelled by sendPrompt
      useAppStore.getState().startNewDraft({ projectId: 'proj_a' });
      vi.advanceTimersByTime(100);
      await useAppStore.getState().sendPrompt('Go immediately');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).not.toHaveBeenCalled();

      // Cancelled by selectSession
      useAppStore.getState().startNewDraft({ projectId: 'proj_a' });
      vi.advanceTimersByTime(100);
      await useAppStore.getState().selectSession('local', 'sess_existing');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).not.toHaveBeenCalled();

      // Transient network error is swallowed silently without toasts or disabling future hints
      useAppStore.setState({ toasts: [] });
      prewarmSpy.mockRejectedValueOnce(new Error('network blip'));
      useAppStore.getState().startNewDraft({ projectId: 'proj_a' });
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(1);
      expect(useAppStore.getState().toasts).toEqual([]);

      // 404/405 unsupported is memoized per server without blocking remote_1
      prewarmSpy.mockResolvedValueOnce({ unsupported: true });
      useAppStore.getState().setDraftProjectId('proj_b');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(2);

      useAppStore.getState().setDraftProjectId('proj_a');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(2);

      prewarmSpy.mockResolvedValueOnce({});
      useAppStore.getState().scheduleDraftPrewarm('remote_1', { projectId: 'proj_r', sandbox: false });
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(3);
      expect(prewarmSpy).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'remote_1' }), 'proj_r', false);

      // Reconnecting local from a disconnected state clears unsupported memoization
      vi.spyOn(bridgeClient, 'getInfo').mockResolvedValueOnce({
        info: {
          server_name: 'This PC', bridge_version: '1.2.0', agy_version: '1.5',
          auth_status: 'authenticated', agy_ready: true, latest_seq: 1,
          active_task_count: 0, pending_permission_count: 0,
        },
        latencyMs: 1,
      });
      vi.spyOn(bridgeClient, 'listSessions').mockResolvedValueOnce([]);
      vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValueOnce([]);
      vi.spyOn(bridgeClient, 'listProjects').mockResolvedValueOnce([]);
      vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValueOnce(null as never);
      useAppStore.setState((s) => ({
        servers: s.servers.map((srv) =>
          srv.id === 'local' ? { ...srv, connectionState: 'reconnecting' } : srv
        ),
      }));
      await useAppStore.getState().refreshServer('local');
      prewarmSpy.mockResolvedValueOnce({});
      useAppStore.getState().setDraftProjectId('proj_c');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(4);
    } finally {
      vi.useRealTimers();
    }
  });

  it('schedules draft prewarm when initialize or selectServer lands on an empty draft canvas', async () => {
    vi.useFakeTimers();
    try {
      stubLiveBridge(0);
      const prewarmSpy = vi.spyOn(bridgeClient, 'prewarmSession').mockResolvedValue({});
      await useAppStore.getState().initialize();
      expect(useAppStore.getState().activeSessionId).toBeNull();
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(1);
      expect(prewarmSpy).toHaveBeenCalledWith(expect.objectContaining({ id: 'local' }), '', false);

      useAppStore.setState((s) => ({
        servers: [...s.servers, makeServer('remote_empty', 'EmptyBox', 'http://100.64.0.20:8787')],
      }));
      await useAppStore.getState().selectServer('remote_empty');
      await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      expect(prewarmSpy).toHaveBeenCalledTimes(2);
      expect(prewarmSpy).toHaveBeenLastCalledWith(
        expect.objectContaining({ id: 'remote_empty' }),
        '',
        false
      );
    } finally {
      vi.useRealTimers();
    }
  });

  it('shows optimistic user message immediately during lazy draft send, promotes atomically on create, and rolls back on failure', async () => {
    const { emit } = stubLiveBridge(0);
    await useAppStore.getState().initialize();
    useAppStore.setState({ draftProjectId: 'proj_a', activeSessionId: null });

    let resolveCreate!: (val: Awaited<ReturnType<typeof bridgeClient.createSession>>) => void;
    let resolvePrompt!: (val: Awaited<ReturnType<typeof bridgeClient.sendPrompt>>) => void;
    const createSpy = vi.spyOn(bridgeClient, 'createSession').mockImplementationOnce(
      () => new Promise((resolve) => { resolveCreate = resolve; })
    );
    const sendSpy = vi.spyOn(bridgeClient, 'sendPrompt').mockImplementationOnce(
      () => new Promise((resolve) => { resolvePrompt = resolve; })
    );

    const sawEmptyActiveTimeline: boolean[] = [];
    const unsub = useAppStore.subscribe((state) => {
      if (state.activeSessionId === 'sess_draft_opt') {
        const items = state.chatItemsBySession['local::sess_draft_opt'] ?? [];
        if (items.length === 0) sawEmptyActiveTimeline.push(true);
      }
    });

    const pendingSend = useAppStore.getState().sendPrompt('Hello instantly');
    expect(useAppStore.getState().isSendingPrompt).toBe(true);
    expect(useAppStore.getState().pendingDraftMessage).toMatchObject({
      serverId: 'local',
      text: 'Hello instantly',
    });

    resolveCreate({
      session: makeSession('sess_draft_opt', 'proj_a'),
      session_id: 'sess_draft_opt',
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    await vi.waitFor(() => expect(sendSpy).toHaveBeenCalledTimes(1));
    unsub();

    expect(sawEmptyActiveTimeline).toEqual([]);
    expect(useAppStore.getState().pendingDraftMessage).toBeNull();
    expect(useAppStore.getState().chatItemsBySession['local::sess_draft_opt']).toMatchObject([
      { kind: 'user_message', text: 'Hello instantly' },
    ]);

    // Confirm WS turn.started arriving before POST /prompt resolves deduplicates cleanly
    emit(1, 'turn.started', 'sess_draft_opt', { turn_id: 'turn_opt_1', user_message: 'Hello instantly' });
    await vi.waitFor(() =>
      expect(useAppStore.getState().chatItemsBySession['local::sess_draft_opt']?.[0]?.seq).toBe(1)
    );

    resolvePrompt({ turn_id: 'turn_opt_1', queue_id: '', accepted: true, queued: false, position: 0 });
    expect(await pendingSend).toBe(true);
    expect(useAppStore.getState().chatItemsBySession['local::sess_draft_opt']).toHaveLength(1);
    expect(createSpy).toHaveBeenCalledTimes(1);

    // Draft createSession failure clears pendingDraftMessage and returns false
    useAppStore.getState().startNewDraft({ projectId: 'proj_a' });
    createSpy.mockRejectedValueOnce(new Error('bridge down'));
    expect(await useAppStore.getState().sendPrompt('Will fail on create')).toBe(false);
    expect(useAppStore.getState().pendingDraftMessage).toBeNull();
    expect(useAppStore.getState().isSendingPrompt).toBe(false);
  });

  it('shows optimistic user message immediately on active session send, removes when queued, and scopes rollback on failure', async () => {
    const sessA = makeSession('sess_a', 'proj_a');
    const sessB = makeSession('sess_b', 'proj_a');
    useAppStore.setState({
      sessionsByServer: { local: [sessA, sessB] },
      activeSessionId: 'sess_a',
      chatItemsBySession: {
        'local::sess_b': [
          {
            kind: 'user_message',
            id: 'msg_b_1',
            seq: 1,
            timestamp: '2026-12-02T00:00:00Z',
            turnId: 'tb1',
            text: 'Keep me in B',
            attachments: [],
          },
        ],
      },
    });

    // 1. Failure after user switches away mid-flight removes only sess_a optimistic item
    let rejectPrompt!: (err: Error) => void;
    const sendSpy = vi.spyOn(bridgeClient, 'sendPrompt').mockImplementationOnce(
      () => new Promise((_resolve, reject) => { rejectPrompt = reject; })
    );
    const failingSend = useAppStore.getState().sendPrompt('Optimistic A');
    expect(useAppStore.getState().chatItemsBySession['local::sess_a']).toMatchObject([
      { kind: 'user_message', text: 'Optimistic A' },
    ]);
    useAppStore.setState({ activeSessionId: 'sess_b' });
    rejectPrompt(new Error('send failed'));
    expect(await failingSend).toBe(false);
    expect(useAppStore.getState().chatItemsBySession['local::sess_a']).toEqual([]);
    expect(useAppStore.getState().chatItemsBySession['local::sess_b']).toMatchObject([
      { id: 'msg_b_1', text: 'Keep me in B' },
    ]);

    // 2. Queued response moves the optimistic message out of timeline into queuedPromptsBySession
    useAppStore.setState({ activeSessionId: 'sess_a' });
    let resolveQueued!: (val: Awaited<ReturnType<typeof bridgeClient.sendPrompt>>) => void;
    sendSpy.mockImplementationOnce(
      () => new Promise((resolve) => { resolveQueued = resolve; })
    );
    const queuedSend = useAppStore.getState().sendPrompt('Queued follow-up');
    expect(useAppStore.getState().chatItemsBySession['local::sess_a']).toMatchObject([
      { kind: 'user_message', text: 'Queued follow-up' },
    ]);
    resolveQueued({ turn_id: '', queue_id: 'q_1', accepted: true, queued: true, position: 1 });
    expect(await queuedSend).toBe(true);
    expect(useAppStore.getState().chatItemsBySession['local::sess_a']).toEqual([]);
    expect(useAppStore.getState().queuedPromptsBySession['local::sess_a']).toMatchObject([
      { queue_id: 'q_1', text: 'Queued follow-up' },
    ]);
  });

  it('deduplicates sessionsByServer in createSession when WS session.created arrives before HTTP 201 resolves', async () => {
    const { emit } = stubLiveBridge(0);
    await useAppStore.getState().initialize();
    const sess = makeSession('sess_race_1', 'proj_a');

    let resolveCreate!: (val: Awaited<ReturnType<typeof bridgeClient.createSession>>) => void;
    vi.spyOn(bridgeClient, 'createSession').mockImplementationOnce(
      () => new Promise((resolve) => { resolveCreate = resolve; })
    );

    const pending = useAppStore.getState().createSession({ projectId: 'proj_a' });
    emit(1, 'session.created', sess.session_id, { session: sess });
    await vi.waitFor(() =>
      expect(useAppStore.getState().sessionsByServer.local).toHaveLength(1)
    );

    resolveCreate({
      session: { ...sess, title: 'Authoritative Title' },
      session_id: sess.session_id,
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    await pending;

    const list = useAppStore.getState().sessionsByServer.local;
    expect(list).toHaveLength(1);
    expect(list[0]).toMatchObject({ session_id: 'sess_race_1', title: 'Authoritative Title' });
  });
});
