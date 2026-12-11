import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { BridgeApiError, bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import { getServerLastAckedSeq, useAppStore } from '../state/useAppStore';
import type { EventEnvelope, ManagedServer, SessionSummary } from '../types/models';
import {
  COMPOSER_DRAFT_DEBOUNCE_MS,
  COMPOSER_DRAFT_STORAGE_KEY,
  COMPOSER_QUEUE_STORAGE_KEY,
  MAX_AUTO_DRAIN_ATTEMPTS,
  MAX_HISTORY_PER_THREAD,
  MAX_STORED_DRAFTS,
  appendPromptHistory,
  clearComposerDraft,
  composerThreadKey,
  computeAutoDrainDelayMs,
  flushComposerDraftSaves,
  isCaretOnFirstLine,
  isCaretOnLastLine,
  loadComposerDraft,
  loadPersistedQueues,
  loadPromptHistory,
  reorderQueueList,
  saveComposerDraftImmediate,
  savePersistedQueues,
  scheduleComposerDraftSave,
  stepPromptHistory,
  withPreEditDraft,
} from './composerDraftStore';

function makeServer(id = 'local'): ManagedServer {
  return {
    id,
    isLocal: id === 'local',
    name: 'This PC',
    baseUrl: 'http://127.0.0.1:18787',
    remoteUrl: 'http://127.0.0.1:18787',
    token: 'tok_test',
    bypassProxy: true,
    pairingUri: '',
    connectionState: 'connected',
    latencyMs: 2,
    platform: 'linux/amd64',
    info: null,
    proxyStatus: null,
    lastAckedSeq: 0,
    error: null,
  };
}

function makeSession(sessionId: string, status: SessionSummary['status'] = 'running'): SessionSummary {
  return {
    session_id: sessionId,
    project_id: 'proj_1',
    cwd: '/repo',
    pool: 'standard',
    title: `Session ${sessionId}`,
    status,
    model: 'model-a',
    thinking_level: 'medium',
    mode: 'default',
    subagent_count: 0,
    running_subagent_count: 0,
    has_swarm: false,
    swarm_working_count: 0,
    swarm_member_count: 0,
    created_at: '2026-12-01T00:00:00Z',
    updated_at: '2026-12-01T00:00:00Z',
  };
}

describe('composerDraftStore primitives', () => {
  beforeEach(() => {
    flushComposerDraftSaves();
    window.localStorage.clear();
  });

  afterEach(() => {
    flushComposerDraftSaves();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('scopes drafts cleanly, debounces writes, preserves pending reads, and prevents clear resurrection', () => {
    vi.useFakeTimers();
    const draftKey = composerThreadKey('local', null);
    const sessKey = composerThreadKey('local', 'sess_1');
    expect(draftKey).toBe('local::__draft__');
    expect(sessKey).toBe('local::sess_1');

    scheduleComposerDraftSave(draftKey, { text: 'new thread draft', mode: 'plan' });
    scheduleComposerDraftSave(sessKey, { text: 'session one draft' });

    // Not flushed to localStorage yet, but synchronous load sees pending text
    expect(window.localStorage.getItem(COMPOSER_DRAFT_STORAGE_KEY)).toBeNull();
    expect(loadComposerDraft(draftKey)).toMatchObject({ text: 'new thread draft', mode: 'plan' });
    expect(loadComposerDraft(sessKey)).toMatchObject({ text: 'session one draft' });

    clearComposerDraft(sessKey);
    vi.advanceTimersByTime(COMPOSER_DRAFT_DEBOUNCE_MS + 10);

    expect(loadComposerDraft(sessKey)).toBeNull();
    expect(loadComposerDraft(draftKey)).toMatchObject({ text: 'new thread draft', mode: 'plan' });
  });

  it('caps stored drafts to MAX_STORED_DRAFTS by recency', () => {
    let now = 1_000;
    vi.spyOn(Date, 'now').mockImplementation(() => {
      now += 10;
      return now;
    });
    for (let i = 0; i < MAX_STORED_DRAFTS + 5; i += 1) {
      saveComposerDraftImmediate(`local::s_${i}`, { text: `draft ${i}` });
    }
    expect(loadComposerDraft('local::s_0')).toBeNull();
    expect(loadComposerDraft(`local::s_${MAX_STORED_DRAFTS + 4}`)?.text).toBe(
      `draft ${MAX_STORED_DRAFTS + 4}`
    );
  });

  it('caps per-thread prompt history at 50 entries, deduplicates consecutive repeats, and stashes unsent draft', () => {
    const key = 'local::hist';
    for (let i = 1; i <= MAX_HISTORY_PER_THREAD + 4; i += 1) {
      appendPromptHistory(key, `prompt ${i}`);
    }
    appendPromptHistory(key, `prompt ${MAX_HISTORY_PER_THREAD + 4}`);
    appendPromptHistory(key, '   ');

    const hist = loadPromptHistory(key);
    expect(hist).toHaveLength(MAX_HISTORY_PER_THREAD);
    expect(hist[0]).toBe('prompt 5');
    expect(hist[hist.length - 1]).toBe(`prompt ${MAX_HISTORY_PER_THREAD + 4}`);

    const step1 = stepPromptHistory({ cursor: -1, stashedDraft: null }, hist, 'work in progress', 'up');
    expect(step1).toEqual({
      state: { cursor: 0, stashedDraft: 'work in progress' },
      text: `prompt ${MAX_HISTORY_PER_THREAD + 4}`,
    });
    const step2 = stepPromptHistory(step1!.state, hist, step1!.text, 'up');
    expect(step2?.text).toBe(`prompt ${MAX_HISTORY_PER_THREAD + 3}`);
    const back1 = stepPromptHistory(step2!.state, hist, step2!.text, 'down');
    expect(back1?.text).toBe(`prompt ${MAX_HISTORY_PER_THREAD + 4}`);
    const backDraft = stepPromptHistory(back1!.state, hist, back1!.text, 'down');
    expect(backDraft).toEqual({
      state: { cursor: -1, stashedDraft: null },
      text: 'work in progress',
    });
  });

  it('evaluates first-line and last-line caret predicates accurately', () => {
    const multi = 'line1\nline2\nline3';
    expect(isCaretOnFirstLine(multi, 0, 0)).toBe(true);
    expect(isCaretOnFirstLine(multi, 5, 5)).toBe(true);
    expect(isCaretOnFirstLine(multi, 6, 6)).toBe(false);
    expect(isCaretOnFirstLine(multi, 0, 2)).toBe(false);

    expect(isCaretOnLastLine(multi, multi.length, multi.length)).toBe(true);
    expect(isCaretOnLastLine(multi, 12, 12)).toBe(true);
    expect(isCaretOnLastLine(multi, 11, 11)).toBe(false);
    expect(isCaretOnLastLine(multi, 12, 14)).toBe(false);
  });

  it('persists local queues, reorders immutably, merges edit-conflict drafts, and computes backoff', () => {
    const key = 'local::sess_q';
    savePersistedQueues({
      [key]: [
        {
          queue_id: 'lq_1',
          session_id: 'sess_q',
          text: 'first',
          attachments: [],
          position: 9,
          created_at: '2026-12-01T00:00:01Z',
          local: true,
        },
        {
          queue_id: 'lq_2',
          session_id: 'sess_q',
          text: 'second',
          attachments: [],
          position: 4,
          created_at: '2026-12-01T00:00:02Z',
          local: true,
        },
      ],
    });
    expect(window.localStorage.getItem(COMPOSER_QUEUE_STORAGE_KEY)).toBeTruthy();
    expect(loadPersistedQueues()[key].map((q) => [q.queue_id, q.position])).toEqual([
      ['lq_1', 1],
      ['lq_2', 2],
    ]);

    const orig = ['a', 'b', 'c'];
    expect(reorderQueueList(orig, 2, 0)).toEqual(['c', 'a', 'b']);
    expect(orig).toEqual(['a', 'b', 'c']);
    expect(reorderQueueList(orig, -1, 1)).toEqual(['a', 'b', 'c']);

    expect(withPreEditDraft('edited', 'draft')).toBe('edited\n\ndraft');
    expect(withPreEditDraft('same', ' same ')).toBe('same');
    expect(withPreEditDraft('edited', '   ')).toBe('edited');
    expect(withPreEditDraft('', 'draft')).toBe('draft');

    expect(computeAutoDrainDelayMs(1)).toBe(750);
    expect(computeAutoDrainDelayMs(2)).toBe(1500);
    expect(computeAutoDrainDelayMs(3)).toBe(2250);
  });
});

describe('useAppStore Wave 1 queue, file index, metadata, and WS contracts', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    window.localStorage.clear();
    vi.spyOn(tauri, 'bridgeWsConnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'updateTrayBadge').mockResolvedValue(undefined);
    useAppStore.setState({
      demoMode: false,
      servers: [makeServer('local')],
      activeServerId: 'local',
      activeSessionId: 'sess_1',
      projectsByServer: {
        local: [
          {
            id: 'proj_1',
            name: 'repo',
            path: '/repo',
            git_branch: 'dev',
            dirty_count: 0,
            active_sessions: 1,
          },
        ],
      },
      sessionsByServer: { local: [makeSession('sess_1', 'running')] },
      queuedPromptsBySession: {},
      localQueuedPromptsBySession: {},
      parkedQueueBySession: {},
      securityWarningBySession: {},
      workspaceFileIndex: [],
      isSendingPrompt: false,
      stagedAttachments: [],
      toasts: [],
    });
  });

  afterEach(() => {
    useAppStore.getState().dispose();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('persists, reorders, updates in place, parks on cancel, and promotes single-flight', async () => {
    const store = useAppStore.getState();
    const first = store.enqueueLocalPrompt('first task');
    const second = store.enqueueLocalPrompt('second task');
    expect(first?.queue_id).toMatch(/^lq_/);
    expect(second?.queue_id).toMatch(/^lq_/);

    useAppStore.getState().reorderLocalQueuedPrompts(1, 0);
    expect(useAppStore.getState().localQueuedPromptsBySession['local::sess_1'].map((q) => q.text)).toEqual([
      'second task',
      'first task',
    ]);
    expect(loadPersistedQueues()['local::sess_1'].map((q) => q.text)).toEqual([
      'second task',
      'first task',
    ]);

    expect(useAppStore.getState().updateLocalQueuedPrompt(second!.queue_id, 'second updated')).toBe(true);
    expect(useAppStore.getState().updateLocalQueuedPrompt('missing', 'noop')).toBe(false);

    const cancelSpy = vi.spyOn(bridgeClient, 'cancelTurn').mockResolvedValue({ cancelled: true });
    await useAppStore.getState().cancelActiveTurn();
    expect(cancelSpy).toHaveBeenCalledWith(expect.anything(), 'sess_1', {
      clear_queue: false,
      dispatch_queued: false,
    });
    expect(useAppStore.getState().parkedQueueBySession['local::sess_1']).toBe(true);

    let resolveSend!: (v: Awaited<ReturnType<typeof bridgeClient.sendPrompt>>) => void;
    const sendSpy = vi.spyOn(bridgeClient, 'sendPrompt').mockImplementation(
      () => new Promise((resolve) => { resolveSend = resolve; })
    );
    const p1 = useAppStore.getState().promoteQueuedRun(second!.queue_id);
    const p2 = useAppStore.getState().promoteQueuedRun(second!.queue_id);
    expect(sendSpy).toHaveBeenCalledTimes(1);
    expect(useAppStore.getState().parkedQueueBySession['local::sess_1']).toBe(false);
    resolveSend({ turn_id: 't1', queue_id: '', accepted: true, queued: false, position: 0 });
    await Promise.all([p1, p2]);
    expect(useAppStore.getState().localQueuedPromptsBySession['local::sess_1'].map((q) => q.text)).toEqual([
      'first task',
    ]);
  });

  it('parks local queue after MAX_AUTO_DRAIN_ATTEMPTS consecutive drain failures', async () => {
    vi.useFakeTimers();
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
      token: 'tok_test',
      server_name: 'PC',
      pairing_uri: '',
    });
    vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
    vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue(null as never);
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: {
        server_name: 'PC',
        bridge_version: '1.0.0',
        agy_version: '1.5',
        auth_status: 'authenticated',
        agy_ready: true,
        latest_seq: 1,
        active_task_count: 0,
        pending_permission_count: 0,
      },
      latencyMs: 1,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([makeSession('sess_1', 'running')]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);

    await useAppStore.getState().initialize();
    useAppStore.setState({
      activeSessionId: 'sess_1',
      sessionsByServer: { local: [makeSession('sess_1', 'running')] },
    });
    useAppStore.getState().enqueueLocalPrompt('drain me');

    const sendSpy = vi
      .spyOn(bridgeClient, 'sendPrompt')
      .mockRejectedValue(new Error('bridge unavailable'));

    const frame: EventEnvelope = {
      seq: 2,
      ts: '2026-12-01T00:00:05Z',
      session_id: 'sess_1',
      type: 'turn.completed',
      payload: {},
    };
    onFrame?.({ server_id: 'local', data: JSON.stringify(frame) });

    // Flush stream batcher + backoff timers (750ms + 1500ms)
    await vi.advanceTimersByTimeAsync(100);
    await vi.advanceTimersByTimeAsync(800);
    await vi.advanceTimersByTimeAsync(1600);

    expect(sendSpy).toHaveBeenCalledTimes(MAX_AUTO_DRAIN_ATTEMPTS);
    expect(useAppStore.getState().parkedQueueBySession['local::sess_1']).toBe(true);
    expect(useAppStore.getState().localQueuedPromptsBySession['local::sess_1']).toHaveLength(1);
  });

  it('falls back to legacy tree only on HTTP 404/405 and propagates HTTP 500 errors', async () => {
    vi.spyOn(bridgeClient, 'listProjectFiles').mockRejectedValueOnce(
      new BridgeApiError(500, 'INTERNAL_ERROR', 'walk exploded')
    );
    const treeSpy = vi.spyOn(bridgeClient, 'getProjectTree').mockResolvedValue({
      project_id: 'proj_1',
      path: '',
      entries: [
        { name: 'README.md', path: 'README.md', is_dir: false, size: 12, modified_at: '' },
      ],
    });

    await expect(useAppStore.getState().searchWorkspaceFiles('read')).rejects.toThrow('walk exploded');
    expect(treeSpy).not.toHaveBeenCalled();

    vi.spyOn(bridgeClient, 'listProjectFiles').mockRejectedValueOnce(
      new BridgeApiError(404, 'NOT_FOUND', 'not found')
    );
    const legacy = await useAppStore.getState().searchWorkspaceFiles('read');
    expect(treeSpy).toHaveBeenCalledTimes(1);
    expect(legacy?.files.map((f) => f.path)).toEqual(['README.md']);
  });

  it('blocks literal /logout prompts and rolls back patchSessionMeta on bridge failure', async () => {
    const sendSpy = vi.spyOn(bridgeClient, 'sendPrompt');
    expect(await useAppStore.getState().sendPrompt('/logout')).toBe(false);
    expect(sendSpy).not.toHaveBeenCalled();

    vi.spyOn(bridgeClient, 'patchSessionMeta').mockRejectedValueOnce(new Error('network error'));
    const res = await useAppStore.getState().patchSessionMeta('local', 'sess_1', {
      title: 'Renamed',
      pinned: true,
    });
    expect(res).toBeNull();
    expect(useAppStore.getState().sessionsByServer.local[0].title).toBe('Session sess_1');
    expect(useAppStore.getState().sessionsByServer.local[0].pinned).toBeUndefined();
  });

  it('re-fetches authoritative sessions and active history on sync.truncated and updates row on session.updated', async () => {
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
      token: 'tok_test',
      server_name: 'PC',
      pairing_uri: '',
    });
    vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
    vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue(null as never);
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: {
        server_name: 'PC',
        bridge_version: '1.0.0',
        agy_version: '1.5',
        auth_status: 'authenticated',
        agy_ready: true,
        latest_seq: 10,
        active_task_count: 0,
        pending_permission_count: 0,
      },
      latencyMs: 1,
    });
    const listSessionsSpy = vi
      .spyOn(bridgeClient, 'listSessions')
      .mockResolvedValue([makeSession('sess_1', 'idle')]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);
    const eventsSpy = vi
      .spyOn(bridgeClient, 'getSessionEvents')
      .mockResolvedValue({ events: [], latest_seq: 5400 });

    await useAppStore.getState().initialize();
    useAppStore.setState({ activeSessionId: 'sess_1' });

    onFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 0,
        ts: '2026-12-01T00:00:10Z',
        session_id: '',
        type: 'sync.truncated',
        payload: {
          requested_after_seq: 10,
          replayed_count: 2000,
          last_replayed_seq: 2010,
          latest_seq: 5400,
          reason: 'replay_limit_exceeded',
        },
      }),
    });

    await vi.waitFor(() => {
      expect(getServerLastAckedSeq('local')).toBe(5400);
      expect(eventsSpy).toHaveBeenCalledWith(expect.anything(), 'sess_1', 0, 500);
    });
    expect(listSessionsSpy.mock.calls.length).toBeGreaterThanOrEqual(2);

    onFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 5401,
        ts: '2026-12-01T00:00:11Z',
        session_id: 'sess_1',
        type: 'session.updated',
        payload: { session: { ...makeSession('sess_1', 'idle'), title: 'Pinned Thread', pinned: true } },
      }),
    });

    await vi.waitFor(() => {
      expect(useAppStore.getState().sessionsByServer.local[0]).toMatchObject({
        title: 'Pinned Thread',
        pinned: true,
      });
    });
  });

  it('tracks turn.checkpoint and unreadBySession for background sessions and clears unread on selection', async () => {
    let onFrame: ((frame: tauri.BridgeWsEventPayload) => void) | undefined;
    vi.spyOn(tauri, 'isDemoMode').mockReturnValue(false);
    vi.spyOn(tauri, 'onBridgeWsEvent').mockImplementation(async (cb) => {
      onFrame = cb;
      return () => {};
    });
    vi.spyOn(tauri, 'onBridgeWsState').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onWindowsProxyChanged').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'onTrayOpenPairing').mockResolvedValue(() => {});
    vi.spyOn(tauri, 'showNativeNotification').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'getAppPreferences').mockResolvedValue({
      close_to_tray: true,
      launch_at_login: false,
      theme: 'light',
    });
    vi.spyOn(tauri, 'getLocalBridgeInfo').mockResolvedValue({
      status: 'running',
      local_url: 'http://127.0.0.1:18787',
      remote_url: '',
      token: 'tok_test',
      server_name: 'PC',
      pairing_uri: '',
    });
    vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
    vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue(null as never);
    vi.spyOn(bridgeClient, 'getInfo').mockResolvedValue({
      info: {
        server_name: 'PC',
        bridge_version: '1.1.0',
        agy_version: '1.5',
        auth_status: 'authenticated',
        agy_ready: true,
        latest_seq: 1,
        active_task_count: 0,
        pending_permission_count: 0,
      },
      latencyMs: 1,
    });
    vi.spyOn(bridgeClient, 'listSessions').mockResolvedValue([
      makeSession('sess_1', 'idle'),
      makeSession('sess_bg', 'running'),
    ]);
    vi.spyOn(bridgeClient, 'listProjects').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValue(null as never);
    vi.spyOn(bridgeClient, 'activateSession').mockResolvedValue({
      session: makeSession('sess_bg', 'idle'),
      session_id: 'sess_bg',
      config: { config_options: [], modes: [], current_mode_id: 'default' },
      available_commands: [],
    });
    vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValue({ events: [], latest_seq: 5 });
    vi.spyOn(bridgeClient, 'getSessionCommands').mockResolvedValue([]);
    vi.spyOn(bridgeClient, 'getSessionActivity').mockResolvedValue({
      activity: null,
      queued_prompts: [],
    });
    vi.spyOn(bridgeClient, 'listSessionBranches').mockResolvedValue({
      root_session_id: 'sess_bg',
      current_session_id: 'sess_bg',
      branches: [],
    });

    await useAppStore.getState().initialize();
    useAppStore.setState({ activeSessionId: 'sess_1', unreadBySession: {}, checkpointsBySession: {} });

    onFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 2,
        ts: '2026-12-01T00:01:00Z',
        session_id: 'sess_bg',
        type: 'turn.checkpoint',
        payload: {
          turn_id: 'turn_9',
          ref: 'refs/tern/checkpoints/sess_bg/turn_9',
          commit: 'abc1234',
          base_commit: '0001111',
          files_changed: 2,
          additions: 15,
          deletions: 3,
          phase: 'post',
        },
      }),
    });
    onFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 3,
        ts: '2026-12-01T00:01:01Z',
        session_id: 'sess_bg',
        type: 'turn.completed',
        payload: {},
      }),
    });
    // Active session completion must not mark unread
    onFrame?.({
      server_id: 'local',
      data: JSON.stringify({
        seq: 4,
        ts: '2026-12-01T00:01:02Z',
        session_id: 'sess_1',
        type: 'turn.completed',
        payload: {},
      }),
    });

    await vi.waitFor(() => {
      expect(useAppStore.getState().checkpointsBySession['local::sess_bg']).toHaveLength(1);
      expect(useAppStore.getState().unreadBySession['local::sess_bg']).toBe(true);
    });
    expect(useAppStore.getState().unreadBySession['local::sess_1']).toBeUndefined();

    await useAppStore.getState().selectSession('local', 'sess_bg');
    expect(useAppStore.getState().unreadBySession['local::sess_bg']).toBeUndefined();
  });

  it('hydrates unvisited session items for export, emits composer reference insert, and flags 404 unsupported worktrees/checkpoints', async () => {
    useAppStore.setState({
      chatItemsBySession: {},
      unsupportedCapabilitiesByServer: {},
      pendingComposerInsert: null,
      composerFocusNonce: 0,
    });
    const eventsSpy = vi.spyOn(bridgeClient, 'getSessionEvents').mockResolvedValueOnce({
      latest_seq: 2,
      events: [
        {
          seq: 1,
          ts: '2026-12-01T00:00:01Z',
          session_id: 'sess_unvisited',
          type: 'turn.started',
          payload: { turn_id: 't1', user_message: 'Hello export' },
        },
        {
          seq: 2,
          ts: '2026-12-01T00:00:02Z',
          session_id: 'sess_unvisited',
          type: 'session.update',
          payload: { kind: 'message_chunk', text: 'Exported answer' },
        },
      ],
    });
    const items = await useAppStore.getState().fetchSessionItemsForExport('local', 'sess_unvisited');
    expect(eventsSpy).toHaveBeenCalledTimes(1);
    expect(items).toMatchObject([
      { kind: 'user_message', text: 'Hello export' },
      { kind: 'agent_message', text: 'Exported answer' },
    ]);

    useAppStore.getState().insertComposerReference('@src/App.tsx:L42');
    expect(useAppStore.getState().pendingComposerInsert).toEqual({
      text: '@src/App.tsx:L42',
      nonce: 1,
    });
    expect(useAppStore.getState().composerFocusNonce).toBe(1);

    vi.spyOn(tauri, 'bridgeHttpRequest')
      .mockResolvedValueOnce({ status: 404, body: '404 page not found', content_type: 'text/plain' })
      .mockResolvedValueOnce({ status: 404, body: '404 page not found', content_type: 'text/plain' })
      .mockResolvedValueOnce({ status: 500, body: 'boom', content_type: 'text/plain' });

    expect(await useAppStore.getState().loadWorktrees('proj_1')).toEqual([]);
    expect(useAppStore.getState().unsupportedCapabilitiesByServer.local?.worktrees).toBe(true);

    expect(await useAppStore.getState().loadCheckpoints('local', 'sess_1')).toEqual([]);
    expect(useAppStore.getState().unsupportedCapabilitiesByServer.local?.checkpoints).toBe(true);

    await expect(useAppStore.getState().loadGitBranches('proj_1')).rejects.toThrow('boom');
    expect(useAppStore.getState().unsupportedCapabilitiesByServer.local?.gitBranches).toBeUndefined();
  });
});
