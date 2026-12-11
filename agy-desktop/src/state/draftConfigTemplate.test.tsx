import { fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import { Composer } from '../components/Composer';
import type { ManagedServer, ServerInfo, SessionConfigOptions, SessionConfigTemplate } from '../types/models';
import {
  CONFIG_TEMPLATE_STORAGE_KEY,
  MAX_PERSISTED_CONFIG_TEMPLATES,
  PROJECT_FILTER_ALL,
  PROJECT_FILTER_NONE,
  applyRecentConfigToTemplate,
  loadConfigTemplateByServer,
  saveConfigTemplateByServer,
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

function makeTemplate(
  defaultModel = 'model-alpha',
  defaultThinking = 'medium',
  modes = [
    { id: 'default', name: 'Default', description: 'Ask before edits' },
    { id: 'plan', name: 'Plan', description: 'Read-only planning' },
  ]
): SessionConfigOptions {
  return {
    config_options: [
      {
        id: 'model',
        name: 'Model',
        category: 'model',
        current_value: defaultModel,
        options: [
          { value: 'model-alpha', label: 'Model Alpha', description: 'Primary' },
          { value: 'model-beta', label: 'Model Beta', description: 'Fast' },
        ],
      },
      {
        id: 'thought_level',
        name: 'Thinking',
        category: 'thought_level',
        current_value: defaultThinking,
        options: [
          { value: 'low', label: 'Low', description: '' },
          { value: 'medium', label: 'Medium', description: '' },
          { value: 'high', label: 'High', description: '' },
        ],
      },
    ],
    modes,
    current_mode_id: modes[0]?.id ?? null,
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

function stubRefreshDependencies(info: ServerInfo) {
  vi.spyOn(bridgeClient, 'getInfo').mockResolvedValueOnce({ info, latencyMs: 3 });
  vi.spyOn(bridgeClient, 'listSessions').mockResolvedValueOnce([]);
  vi.spyOn(bridgeClient, 'listPendingPermissions').mockResolvedValueOnce([]);
  vi.spyOn(bridgeClient, 'listProjects').mockResolvedValueOnce([]);
  vi.spyOn(bridgeClient, 'getSystemProxy').mockResolvedValueOnce(null as never);
}

describe('Draft config_template hydration, persistence & fallback', () => {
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
      branchesBySession: {},
      parkedBySession: {},
      pendingPermissions: [],
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('hydrates configTemplateByServer from info.config_template on refreshServer and persists to localStorage', async () => {
    const template: SessionConfigTemplate = makeTemplate('model-alpha', 'medium');
    stubRefreshDependencies(makeServerInfo({ config_template: template }));

    await useAppStore.getState().refreshServer('local');

    expect(useAppStore.getState().configTemplateByServer.local).toEqual(template);
    expect(loadConfigTemplateByServer().local).toEqual(template);
    expect(window.localStorage.getItem(CONFIG_TEMPLATE_STORAGE_KEY)).toContain('model-alpha');

    // Modes-only template also hydrates cleanly
    const modesOnly: SessionConfigTemplate = {
      config_options: [],
      modes: [{ id: 'plan', name: 'Plan', description: 'Read only' }],
      current_mode_id: 'plan',
    };
    stubRefreshDependencies(makeServerInfo({ config_template: modesOnly }));
    await useAppStore.getState().refreshServer('remote_1');
    expect(useAppStore.getState().configTemplateByServer.remote_1).toEqual({
      config_options: [],
      modes: [{ id: 'plan', name: 'Plan', description: 'Read only' }],
      current_mode_id: 'plan',
    });

    // Older bridge omitting config_template preserves previously hydrated template
    stubRefreshDependencies(makeServerInfo());
    await useAppStore.getState().refreshServer('local');
    expect(useAppStore.getState().configTemplateByServer.local).toEqual(template);
  });

  it('restores valid localStorage templates on cold boot, ignores corrupt entries, and caps at 20 servers', async () => {
    const validLocal = makeTemplate('model-beta', 'high');
    window.localStorage.setItem(
      CONFIG_TEMPLATE_STORAGE_KEY,
      JSON.stringify({
        local: validLocal,
        bad_null: null,
        bad_primitive: 'oops',
        bad_options: { config_options: 'not-an-array', modes: [] },
        bad_modes: { config_options: [], modes: 42 },
        empty_tpl: { config_options: [], modes: [], current_mode_id: null },
        '   ': validLocal,
      })
    );

    expect(loadConfigTemplateByServer()).toEqual({ local: validLocal });

    // Invalid JSON degrades safely to empty map
    window.localStorage.setItem(CONFIG_TEMPLATE_STORAGE_KEY, '{not-valid-json');
    expect(loadConfigTemplateByServer()).toEqual({});

    // Cap enforcement at MAX_PERSISTED_CONFIG_TEMPLATES (20) keeps the most recent 20
    const many: Record<string, SessionConfigOptions> = {};
    for (let i = 1; i <= MAX_PERSISTED_CONFIG_TEMPLATES + 5; i += 1) {
      many[`srv_${i}`] = makeTemplate();
    }
    saveConfigTemplateByServer(many);
    const loaded = loadConfigTemplateByServer();
    expect(Object.keys(loaded)).toHaveLength(MAX_PERSISTED_CONFIG_TEMPLATES);
    expect(loaded.srv_1).toBeUndefined();
    expect(loaded.srv_5).toBeUndefined();
    expect(loaded.srv_6).toBeDefined();
    expect(loaded[`srv_${MAX_PERSISTED_CONFIG_TEMPLATES + 5}`]).toBeDefined();

    // Cold boot initialize() restores localStorage template immediately before any session is created/opened
    window.localStorage.setItem(CONFIG_TEMPLATE_STORAGE_KEY, JSON.stringify({ local: validLocal }));
    vi.spyOn(tauri, 'isDemoMode').mockReturnValue(false);
    vi.spyOn(tauri, 'onBridgeWsEvent').mockResolvedValue(() => {});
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
      server_name: 'This PC',
      pairing_uri: '',
    });
    vi.spyOn(tauri, 'listRemoteServers').mockResolvedValue([]);
    vi.spyOn(tauri, 'getWindowsProxyStatus').mockResolvedValue(null as never);
    // Simulate older bridge returning no config_template on /info
    stubRefreshDependencies(makeServerInfo());

    await useAppStore.getState().initialize();
    expect(useAppStore.getState().activeSessionId).toBeNull();
    expect(useAppStore.getState().configTemplateByServer.local).toEqual(validLocal);

    render(<Composer />);
    const trigger = screen.getByTestId('model-thinking-trigger');
    expect(trigger).toHaveTextContent('Model Beta');
    expect(screen.queryByTestId('draft-recent-model-badge')).not.toBeInTheDocument();

    fireEvent.click(trigger);
    fireEvent.click(screen.getByRole('option', { name: /Model Alpha/i }));
    expect(useAppStore.getState().lastModelConfigByServer.local).toEqual({ model: 'model-alpha' });
    expect(useAppStore.getState().draftModelManuallySelected).toBe(true);
  });

  it('preserves draftModelManuallySelected when refreshServer updates config_template and recent_config', async () => {
    const initialTemplate = makeTemplate('model-alpha', 'medium');
    useAppStore.setState({
      configTemplateByServer: { local: initialTemplate },
      lastModelConfigByServer: { local: { model: 'model-alpha', thinking_level: 'medium' } },
    });

    useAppStore.getState().setDraftModelConfig({ model: 'model-beta', thinking_level: 'high' });
    expect(useAppStore.getState().draftModelManuallySelected).toBe(true);

    const refreshedTemplate: SessionConfigTemplate = {
      ...makeTemplate('model-alpha', 'low'),
      config_options: [
        {
          id: 'model',
          name: 'Model',
          category: 'model',
          current_value: 'model-alpha',
          options: [
            { value: 'model-alpha', label: 'Model Alpha', description: 'Primary' },
            { value: 'model-beta', label: 'Model Beta', description: 'Fast' },
            { value: 'model-gamma', label: 'Model Gamma', description: 'New' },
          ],
        },
        makeTemplate().config_options[1],
      ],
    };
    stubRefreshDependencies(
      makeServerInfo({
        recent_config: { model: 'model-alpha', thinking_level: 'low' },
        config_template: refreshedTemplate,
      })
    );

    await useAppStore.getState().refreshServer('local');

    expect(useAppStore.getState().draftModelManuallySelected).toBe(true);
    expect(useAppStore.getState().lastModelConfigByServer.local).toEqual({
      model: 'model-beta',
      thinking_level: 'high',
    });
    expect(useAppStore.getState().configTemplateByServer.local?.config_options[0].options).toHaveLength(3);
  });

  it('falls back to dynamic default when recent_config references a model or thinking level absent from config_template', () => {
    const templateWithEmptyCurrent: SessionConfigOptions = {
      config_options: [
        {
          id: 'model',
          name: 'Model',
          category: 'model',
          current_value: '',
          options: [
            { value: 'model-alpha', label: 'Model Alpha', description: '' },
            { value: 'model-beta', label: 'Model Beta', description: '' },
          ],
        },
        {
          id: 'thought_level',
          name: 'Thinking',
          category: 'thought_level',
          current_value: 'stale-thinking',
          options: [
            { value: 'low', label: 'Low', description: '' },
            { value: 'high', label: 'High', description: '' },
          ],
        },
      ],
      modes: [{ id: 'ask', name: 'Ask Mode', description: '' }],
      current_mode_id: null,
    };

    const resolved = applyRecentConfigToTemplate(templateWithEmptyCurrent, {
      model: 'removed-model-v0',
      thinking_level: 'removed-level',
    });
    expect(resolved?.config_options[0].current_value).toBe('model-alpha');
    expect(resolved?.config_options[1].current_value).toBe('low');

    useAppStore.setState({
      configTemplateByServer: { local: templateWithEmptyCurrent },
      lastModelConfigByServer: {
        local: { model: 'removed-model-v0', thinking_level: 'removed-level' },
      },
    });
    render(<Composer />);
    const trigger = screen.getByTestId('model-thinking-trigger');
    expect(trigger).toHaveTextContent('Model Alpha');
    expect(trigger).not.toHaveTextContent('removed-model-v0');
    expect(screen.getByTestId('execution-mode-trigger')).toHaveTextContent('Ask Mode');
  });

  it('prunes deleted remote server config template from store and localStorage', async () => {
    const localTpl = makeTemplate('model-alpha', 'medium');
    const remoteTpl = makeTemplate('model-beta', 'high');
    saveConfigTemplateByServer({ local: localTpl, remote_1: remoteTpl });
    useAppStore.setState({
      configTemplateByServer: { local: localTpl, remote_1: remoteTpl },
    });

    await useAppStore.getState().removeRemoteServer('remote_1');

    expect(useAppStore.getState().configTemplateByServer.remote_1).toBeUndefined();
    expect(useAppStore.getState().configTemplateByServer.local).toEqual(localTpl);
    expect(loadConfigTemplateByServer()).toEqual({ local: localTpl });
  });
});
