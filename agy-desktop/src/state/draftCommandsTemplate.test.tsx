import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import { Composer } from '../components/Composer';
import {
  composerThreadKey,
  flushComposerDraftSaves,
  loadComposerDraft,
  loadPromptHistory,
} from '../lib/composerDraftStore';
import * as mentionSearch from '../lib/mentionSearch';
import * as promptSnippets from '../lib/promptSnippets';
import type {
  ManagedServer,
  ServerInfo,
  SessionConfigOptions,
  SessionSummary,
  SlashCommandItem,
} from '../types/models';
import {
  COMMANDS_TEMPLATE_STORAGE_KEY,
  DRAFT_PREWARM_DEBOUNCE_MS,
  MAX_PERSISTED_COMMANDS_TEMPLATES,
  PROJECT_FILTER_ALL,
  PROJECT_FILTER_NONE,
  loadCommandsTemplateByServer,
  saveCommandsTemplateByServer,
  sessionKey,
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

function makeServerInfo(overrides: Partial<ServerInfo> = {}): ServerInfo {
  return {
    server_name: 'This PC',
    bridge_version: '1.2.0',
    agy_version: '1.5.21',
    auth_status: 'authenticated',
    agy_ready: true,
    latest_seq: 1,
    active_task_count: 0,
    pending_permission_count: 0,
    ...overrides,
  };
}

function makeSession(sessionId: string, projectId = ''): SessionSummary {
  return {
    session_id: sessionId,
    project_id: projectId,
    cwd: '/workspace/demo',
    pool: 'standard',
    title: 'Thread',
    status: 'idle',
    model: 'model-a',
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
}

const EMPTY_CONFIG: SessionConfigOptions = {
  config_options: [],
  modes: [],
  current_mode_id: null,
};

function stubRefreshDependencies(info: ServerInfo) {
  vi.spyOn(bridgeClient, 'getInfo').mockResolvedValueOnce({ info, latencyMs: 3 });
  vi.spyOn(bridgeClient, 'listSessions').mockResolvedValueOnce([]);
  vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValueOnce([]);
  vi.spyOn(bridgeClient, 'listProjects').mockResolvedValueOnce([]);
  vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValueOnce(null as never);
}

describe('Draft available_commands template hydration, persistence & Composer slash UX', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    window.localStorage.clear();
    vi.spyOn(tauri, 'bridgeWsConnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'bridgeWsDisconnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'deleteRemoteServer').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'updateTrayBadge').mockResolvedValue(undefined);
    useAppStore.setState({
      demoMode: false,
      rightPaneOpen: false,
      isSendingPrompt: false,
      btwCard: null,
      pendingDraftMessage: null,
      toasts: [],
      servers: [
        makeServer('local', 'This PC', 'http://127.0.0.1:18787'),
        makeServer('remote_1', 'gpu-box', 'http://100.64.0.14:8787'),
      ],
      activeServerId: 'local',
      activeSessionId: null,
      selectedProjectFilter: PROJECT_FILTER_ALL,
      lastProjectByServer: {},
      lastModelConfigByServer: {},
      configTemplateByServer: {},
      commandsTemplateByServer: {},
      draftProjectId: PROJECT_FILTER_NONE,
      draftProjectManuallySelected: false,
      draftModelManuallySelected: false,
      draftMode: null,
      draftAutoApproveAll: false,
      draftSandbox: false,
      draftWorktreePath: null,
      draftAdditionalDirs: [],
      projectsByServer: {},
      sessionsByServer: {},
      chatItemsBySession: {},
      configBySession: {},
      commandsBySession: {},
      contextUsageBySession: {},
      metricsBySession: {},
      activityBySession: {},
      queuedPromptsBySession: {},
      localQueuedPromptsBySession: {},
      branchesBySession: {},
      parkedBySession: {},
      pendingPermissions: [],
    });
  });

  afterEach(() => {
    flushComposerDraftSaves();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('normalizes optional top-level available_commands in getInfo and prewarmSession while staying backward-compatible', async () => {
    const target = { id: 'local', baseUrl: 'http://127.0.0.1:18787', token: 'tok' };
    const httpSpy = vi
      .spyOn(tauri, 'bridgeHttpRequest')
      .mockResolvedValueOnce({
        status: 200,
        content_type: 'application/json',
        body: JSON.stringify(
          makeServerInfo({
            available_commands: [
              { name: '/review', description: ' Review diff ' },
              { name: 'REVIEW', description: 'Duplicate ignored' },
              { name: '  ', description: 'Blank ignored' },
            ],
          })
        ),
      })
      .mockResolvedValueOnce({
        status: 200,
        content_type: 'application/json',
        body: JSON.stringify({
          available_commands: [{ name: '/deploy', description: 'Deploy build' }],
        }),
      })
      .mockResolvedValueOnce({
        status: 200,
        content_type: 'application/json',
        body: JSON.stringify({}),
      });

    const { info } = await bridgeClient.getInfo(target);
    expect(info.available_commands).toEqual([
      { name: 'review', description: 'Review diff', source: 'session' },
    ]);

    const warmWithCmds = await bridgeClient.prewarmSession(target, 'proj_a', false);
    expect(warmWithCmds).toEqual({
      available_commands: [{ name: 'deploy', description: 'Deploy build', source: 'session' }],
    });

    const warmEmpty = await bridgeClient.prewarmSession(target, 'proj_a', false);
    expect(warmEmpty).toEqual({});
    expect(httpSpy).toHaveBeenCalledTimes(3);
  });

  it('sanitizes persisted templates, skips empty/corrupt entries, and enforces the 20-server cap', () => {
    window.localStorage.setItem(
      COMMANDS_TEMPLATE_STORAGE_KEY,
      JSON.stringify({
        empty_srv: [],
        bad_srv: 'not-an-array',
        good_srv: [{ name: '/triage', description: 'Triage issues' }, { name: 42 }],
      })
    );
    expect(loadCommandsTemplateByServer()).toEqual({
      good_srv: [{ name: 'triage', description: 'Triage issues', source: 'session' }],
    });

    const oversized: Record<string, SlashCommandItem[]> = {};
    for (let i = 0; i < MAX_PERSISTED_COMMANDS_TEMPLATES + 5; i += 1) {
      oversized[`srv_${i}`] = [{ name: `cmd_${i}`, description: `desc ${i}`, source: 'session' }];
    }
    saveCommandsTemplateByServer(oversized);
    const loaded = loadCommandsTemplateByServer();
    expect(Object.keys(loaded)).toHaveLength(MAX_PERSISTED_COMMANDS_TEMPLATES);
    expect(loaded.srv_0).toBeUndefined();
    expect(loaded[`srv_${MAX_PERSISTED_COMMANDS_TEMPLATES + 4}`]).toEqual([
      {
        name: `cmd_${MAX_PERSISTED_COMMANDS_TEMPLATES + 4}`,
        description: `desc ${MAX_PERSISTED_COMMANDS_TEMPLATES + 4}`,
        source: 'session',
      },
    ]);
  });

  it('hydrates from /api/v1/info without overwriting cached commands on empty arrays, keeps servers isolated, and prunes on removeRemoteServer', async () => {
    const localCmds: SlashCommandItem[] = [
      { name: 'review', description: 'Local review', source: 'session' },
    ];
    const remoteCmds: SlashCommandItem[] = [
      { name: 'gpu-bench', description: 'Remote benchmark', source: 'session' },
    ];

    stubRefreshDependencies(makeServerInfo({ available_commands: localCmds }));
    await useAppStore.getState().refreshServer('local');
    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(localCmds);
    expect(loadCommandsTemplateByServer().local).toEqual(localCmds);

    // Empty / omitted response must not wipe cached template
    stubRefreshDependencies(makeServerInfo({ available_commands: [] }));
    await useAppStore.getState().refreshServer('local');
    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(localCmds);

    // Remote server stays strictly isolated
    stubRefreshDependencies(makeServerInfo({ available_commands: remoteCmds }));
    await useAppStore.getState().refreshServer('remote_1');
    expect(useAppStore.getState().commandsTemplateByServer).toEqual({
      local: localCmds,
      remote_1: remoteCmds,
    });

    await useAppStore.getState().removeRemoteServer('remote_1');
    expect(useAppStore.getState().commandsTemplateByServer.remote_1).toBeUndefined();
    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(localCmds);
    expect(loadCommandsTemplateByServer()).toEqual({ local: localCmds });
  });

  it('hydrates commandsTemplateByServer from prewarmSession response when non-empty', async () => {
    vi.useFakeTimers();
    const prewarmCmds: SlashCommandItem[] = [
      { name: 'audit', description: 'Run security audit', source: 'session' },
    ];
    vi.spyOn(bridgeClient, 'prewarmSession').mockResolvedValueOnce({
      available_commands: prewarmCmds,
    });

    useAppStore.getState().scheduleDraftPrewarm('local', { projectId: 'proj_a', sandbox: false });
    await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
    await Promise.resolve();

    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(prewarmCmds);
    expect(loadCommandsTemplateByServer().local).toEqual(prewarmCmds);
  });

  it('preserves earlier non-empty session commands on createSession when response returns [] and updates commands on patchActiveSessionConfig & selectSession', async () => {
    const sid = 'sess_new_1';
    const key = sessionKey('local', sid);
    const earlyWsCmds: SlashCommandItem[] = [
      { name: 'early-sync', description: 'Arrived via WS mid-create', source: 'session' },
    ];
    const patchedCmds: SlashCommandItem[] = [
      { name: 'after-patch', description: 'Updated after config patch', source: 'session' },
    ];
    const selectedCmds: SlashCommandItem[] = [
      { name: 'from-select', description: 'Loaded via activate', source: 'session' },
    ];

    vi.spyOn(bridgeClient, 'createSession').mockImplementationOnce(async () => {
      // Simulate an earlier WS available_commands_update populating commandsBySession before createSession settles
      useAppStore.setState((s) => ({
        commandsBySession: { ...s.commandsBySession, [key]: earlyWsCmds },
      }));
      return {
        session: makeSession(sid),
        session_id: sid,
        config: EMPTY_CONFIG,
        available_commands: [],
      };
    });

    await useAppStore.getState().createSession({});
    expect(useAppStore.getState().commandsBySession[key]).toEqual(earlyWsCmds);
    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(earlyWsCmds);

    vi.spyOn(bridgeClient, 'patchSessionConfig').mockResolvedValueOnce({
      session: makeSession(sid),
      session_id: sid,
      config: EMPTY_CONFIG,
      available_commands: patchedCmds,
    });
    await useAppStore.getState().patchActiveSessionConfig({ mode: 'plan' });
    expect(useAppStore.getState().commandsBySession[key]).toEqual(patchedCmds);
    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(patchedCmds);

    // Empty patch response keeps previously stored commands intact
    vi.spyOn(bridgeClient, 'patchSessionConfig').mockResolvedValueOnce({
      session: makeSession(sid),
      session_id: sid,
      config: EMPTY_CONFIG,
      available_commands: [],
    });
    await useAppStore.getState().patchActiveSessionConfig({ mode: 'default' });
    expect(useAppStore.getState().commandsBySession[key]).toEqual(patchedCmds);
    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(patchedCmds);

    const sid2 = 'sess_existing_2';
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValueOnce({
      session: makeSession(sid2),
      session_id: sid2,
      config: EMPTY_CONFIG,
      available_commands: selectedCmds,
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValueOnce({
      events: [],
      latest_seq: 1,
    });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValueOnce([]);
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValueOnce({
      activity: null,
      queued_prompts: [],
    });
    vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValueOnce({
      root_session_id: sid2,
      current_session_id: sid2,
      branches: [],
    });

    await useAppStore.getState().selectSession('local', sid2);
    expect(useAppStore.getState().commandsBySession[sessionKey('local', sid2)]).toEqual(
      selectedCmds
    );
    expect(useAppStore.getState().commandsTemplateByServer.local).toEqual(selectedCmds);
  });

  it('persists commandsTemplateByServer when WS available_commands_update flushes', async () => {
    let onFrame: ((frame: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'isDemoMode').mockReturnValue(false);
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      onFrame = cb;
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
      remote_url: '',
      token: 'tok_local',
      server_name: 'PC',
      pairing_uri: '',
    });
    vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
    vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue(null as never);
    stubRefreshDependencies(makeServerInfo());

    await useAppStore.getState().initialize();
    expect(onFrame).toBeDefined();

    onFrame!({
      server_id: 'local',
      data: JSON.stringify({
        seq: 2,
        ts: '2026-12-11T00:00:02Z',
        session_id: 'sess_ws',
        type: 'session.update',
        payload: {
          kind: 'available_commands_update',
          available_commands: [{ name: '/release-notes', description: 'Generate release notes' }],
        },
      }),
    });

    await waitFor(() => {
      expect(useAppStore.getState().commandsTemplateByServer.local).toEqual([
        { name: 'release-notes', description: 'Generate release notes', source: 'session' },
      ]);
    });
    expect(loadCommandsTemplateByServer().local).toEqual([
      { name: 'release-notes', description: 'Generate release notes', source: 'session' },
    ]);
  });

  it('renders dynamic server-template commands in draft popover, excludes /btw, falls back until session commands load, and wires + menu slash entry', () => {
    const localCmds: SlashCommandItem[] = [
      { name: 'ship-it', description: 'Ship verified branch', source: 'session' },
    ];
    const remoteCmds: SlashCommandItem[] = [
      { name: 'remote-only', description: 'Remote task', source: 'session' },
    ];
    const activeSessionCmds: SlashCommandItem[] = [
      { name: 'session-live', description: 'Authoritative command', source: 'session' },
    ];
    useAppStore.setState({
      activeServerId: 'local',
      activeSessionId: null,
      commandsTemplateByServer: { local: localCmds, remote_1: remoteCmds },
    });

    render(<Composer />);
    const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;
    expect(textarea.placeholder).toContain('/ 命令');
    expect(textarea.placeholder).not.toContain('/btw');

    // Open + menu in draft: shows slash command entry and hides session-only /btw
    fireEvent.click(screen.getByRole('button', { name: 'Composer actions' }));
    const plusMenu = screen.getByTestId('composer-plus-menu');
    expect(within(plusMenu).getByTestId('composer-plus-slash')).toBeInTheDocument();
    expect(within(plusMenu).queryByTestId('composer-plus-btw')).not.toBeInTheDocument();

    fireEvent.click(within(plusMenu).getByTestId('composer-plus-slash'));
    expect(textarea.value).toBe('/');
    const listbox = screen.getByRole('listbox', { name: 'Slash commands' });
    expect(within(listbox).getByText('/ship-it')).toBeInTheDocument();
    expect(within(listbox).queryByText('/remote-only')).not.toBeInTheDocument();
    expect(within(listbox).queryByText('/btw')).not.toBeInTheDocument();

    // Switching server switches draft template cleanly (no cross-server leak)
    act(() => {
      useAppStore.setState({ activeServerId: 'remote_1' });
    });
    fireEvent.change(textarea, { target: { value: '/', selectionStart: 1 } });
    const remoteList = screen.getByRole('listbox', { name: 'Slash commands' });
    expect(within(remoteList).getByText('/remote-only')).toBeInTheDocument();
    expect(within(remoteList).queryByText('/ship-it')).not.toBeInTheDocument();

    // Active session with empty commandsBySession falls back to server template and shows /btw
    const sid = 'sess_active';
    const key = sessionKey('local', sid);
    act(() => {
      useAppStore.setState({
        activeServerId: 'local',
        activeSessionId: sid,
        sessionsByServer: { local: [makeSession(sid)] },
        commandsBySession: { [key]: [] },
      });
    });
    fireEvent.change(textarea, { target: { value: '/', selectionStart: 1 } });
    const activeFallbackList = screen.getByRole('listbox', { name: 'Slash commands' });
    expect(within(activeFallbackList).getByText('/ship-it')).toBeInTheDocument();
    expect(within(activeFallbackList).getByText('/btw')).toBeInTheDocument();

    // Once authoritative session commands arrive, they replace the template fallback
    act(() => {
      useAppStore.setState({ commandsBySession: { [key]: activeSessionCmds } });
    });
    const liveList = screen.getByRole('listbox', { name: 'Slash commands' });
    expect(within(liveList).getByText('/session-live')).toBeInTheDocument();
    expect(within(liveList).queryByText('/ship-it')).not.toBeInTheDocument();

    // Active session + menu includes /btw and updates text & cursor cleanly
    fireEvent.change(textarea, { target: { value: 'check port', selectionStart: 10 } });
    fireEvent.click(screen.getByRole('button', { name: 'Composer actions' }));
    fireEvent.click(screen.getByTestId('composer-plus-btw'));
    expect(textarea.value).toBe('/btw check port');
  });

  it('shows a non-blocking hint for bare / when zero slash entries exist, while hiding unmatched queries', () => {
    vi.spyOn(mentionSearch, 'filterVisibleSlashCommands').mockReturnValue([]);
    vi.spyOn(promptSnippets, 'loadPromptSnippets').mockReturnValue([]);
    render(<Composer />);
    const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;

    fireEvent.change(textarea, { target: { value: '/', selectionStart: 1 } });
    expect(screen.getByTestId('slash-empty-hint')).toBeInTheDocument();

    fireEvent.change(textarea, { target: { value: '/nope', selectionStart: 5 } });
    expect(screen.queryByRole('listbox', { name: 'Slash commands' })).not.toBeInTheDocument();
  });

  it('keeps user input untouched without pushing history or optimistic message when live-draft /btw is rejected', async () => {
    const createSpy = vi.spyOn(bridgeClient, 'createSession');
    render(<Composer />);
    const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;
    const draftKey = composerThreadKey('local', null);

    // Empty /btw in draft
    fireEvent.change(textarea, { target: { value: '/btw', selectionStart: 4 } });
    await act(async () => {
      fireEvent.keyDown(textarea, { key: 'Enter' });
    });
    expect(textarea.value).toBe('/btw');
    expect(loadPromptHistory(draftKey)).toEqual([]);
    expect(useAppStore.getState().pendingDraftMessage).toBeNull();
    expect(createSpy).not.toHaveBeenCalled();

    // /btw with question in live draft
    fireEvent.change(textarea, { target: { value: '/btw what port?', selectionStart: 15 } });
    await act(async () => {
      fireEvent.keyDown(textarea, { key: 'Enter' });
    });
    expect(textarea.value).toBe('/btw what port?');
    expect(loadPromptHistory(draftKey)).toEqual([]);
    expect(useAppStore.getState().pendingDraftMessage).toBeNull();
    expect(useAppStore.getState().btwCard?.status).toBe('error');
    expect(createSpy).not.toHaveBeenCalled();
  });

  it('restores text and draft mode/autoApproveAll cleanly on failed draft submissions', async () => {
    const origSendPrompt = useAppStore.getState().sendPrompt;
    const rafSpy = vi.spyOn(window, 'requestAnimationFrame').mockImplementation((cb) => {
      cb(0);
      return 1;
    });
    try {
      // 1. Staying on the same draft restores text and cursorPos/caret at the end
      useAppStore.setState({
        activeServerId: 'local',
        activeSessionId: null,
        sendPrompt: vi.fn().mockResolvedValue(false),
      });
      const { unmount } = render(<Composer />);
      const sameTextarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;
      const setRangeSpy = vi.spyOn(sameTextarea, 'setSelectionRange');
      fireEvent.change(sameTextarea, { target: { value: '/unmatched', selectionStart: 10 } });
      await act(async () => {
        fireEvent.keyDown(sameTextarea, { key: 'Enter' });
      });
      expect(sameTextarea.value).toBe('/unmatched');
      expect(setRangeSpy).toHaveBeenLastCalledWith(10, 10);
      unmount();

      // 2. Switching threads mid-flight preserves draft text, mode, and autoApproveAll on ::__draft__
      let resolveSend!: (ok: boolean) => void;
      const sendPromise = new Promise<boolean>((resolve) => {
        resolveSend = resolve;
      });
      const sid = 'sess_other';
      window.localStorage.clear();
      useAppStore.setState({
        activeServerId: 'local',
        activeSessionId: null,
        draftMode: 'plan',
        draftAutoApproveAll: true,
        sessionsByServer: { local: [makeSession(sid)] },
        sendPrompt: vi.fn(() => sendPromise),
      });

      render(<Composer />);
      const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;
      fireEvent.change(textarea, { target: { value: '/deploy staging', selectionStart: 15 } });

      act(() => {
        fireEvent.keyDown(textarea, { key: 'Enter' });
      });
      act(() => {
        useAppStore.setState({ activeSessionId: sid });
      });
      await act(async () => {
        resolveSend(false);
        await sendPromise;
      });

      expect(loadComposerDraft(composerThreadKey('local', null))).toMatchObject({
        text: '/deploy staging',
        mode: 'plan',
        autoApproveAll: true,
      });
    } finally {
      rafSpy.mockRestore();
      useAppStore.setState({ sendPrompt: origSendPrompt });
    }
  });
});
