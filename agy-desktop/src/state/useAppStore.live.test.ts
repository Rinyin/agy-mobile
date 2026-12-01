import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import type { ManagedServer, ProjectSummary, SessionSummary } from '../types/models';
import { useAppStore } from './useAppStore';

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

describe('useAppStore Live Bridge Behavior', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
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
      selectedProjectFilter: '__all__',
      projectsByServer: {},
      sessionsByServer: {},
      chatItemsBySession: {},
      configBySession: {},
      commandsBySession: {},
      contextUsageBySession: {},
      activityBySession: {},
      queuedPromptsBySession: {},
      pendingPermissions: [],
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
});
