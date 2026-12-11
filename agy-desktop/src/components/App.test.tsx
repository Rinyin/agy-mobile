import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as tauri from '../api/tauri';
import { App } from '../App';
import { bridgeClient } from '../api/bridgeClient';
import { ChatCanvas } from './ChatCanvas';
import { NewSessionModal } from './modals/ServerModals';
import { PermissionBar } from './PermissionBar';
import {
  DRAFT_PREWARM_DEBOUNCE_MS,
  LAST_PROJECT_STORAGE_KEY,
  PROJECT_FILTER_NONE,
  useAppStore,
} from '../state/useAppStore';

describe('Desktop UI Components & Store Transitions', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    window.localStorage.clear();
    window.history.replaceState({}, '', '/?demo=1&theme=light');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('boots in demo mode with Codex rounded shell, machine switcher dropdown, theme switch, and Command Palette', async () => {
    render(<App />);

    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
      expect(screen.getByTestId('machine-switcher-trigger')).toBeInTheDocument();
      expect(useAppStore.getState().servers.length).toBeGreaterThan(0);
    });

    // Open Codex-style Machine Switcher dropdown -> shows Local PC + Remote server
    fireEvent.click(screen.getByTestId('machine-switcher-trigger'));
    const machinePopover = screen.getByTestId('machine-switcher-popover');
    expect(within(machinePopover).getByText('This PC (Local)')).toBeInTheDocument();
    expect(within(machinePopover).getByText('ubuntu-gpu-01')).toBeInTheDocument();

    expect(document.documentElement.getAttribute('data-theme')).toBe('light');

    // Theme lives in the sidebar's secondary Settings menu (Codex-style)
    fireEvent.click(screen.getByRole('button', { name: 'Settings and more' }));
    const settingsMenu = screen.getByTestId('settings-menu');
    expect(within(settingsMenu).getByText('MCP 与扩展')).toBeInTheDocument();
    expect(within(settingsMenu).getByText('配额与用量')).toBeInTheDocument();
    fireEvent.click(within(settingsMenu).getByRole('button', { name: 'Dark theme' }));
    await waitFor(() => {
      expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    });

    // Open Command Palette via Ctrl+K
    fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
    expect(await screen.findByRole('dialog', { name: 'Command Palette' })).toBeInTheDocument();
  });

  it('renders PermissionBar with graded risk badge, diff preview toggle, and dynamic ACP options', async () => {
    const onRespond = vi.fn().mockResolvedValue(undefined);
    render(
      <PermissionBar
        permissions={[
          {
            req_id: 'perm_1',
            session_id: 'sess_1',
            server_id: 'local',
            tool_name: 'run_command',
            title: 'Run tests',
            summary: 'Run go test',
            command_or_path: 'go test ./...',
            diff_preview: '--- a/x.go\n+++ b/x.go\n@@ -1 +1 @@\n-old\n+new',
            risk_level: 'high',
            options: [
              { option_id: 'allow_once', label: 'Allow Once', kind: 'allow_once' },
              { option_id: 'reject_once', label: 'Reject', kind: 'reject_once' },
            ],
            created_at: '',
          },
        ]}
        onRespond={onRespond}
      />
    );

    expect(screen.getByText('High Risk')).toBeInTheDocument();
    expect(screen.getByText('go test ./...')).toBeInTheDocument();

    fireEvent.click(screen.getByText('Inspect diff preview'));
    expect(screen.getByText('+new')).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Allow Once' }));
    await waitFor(() => {
      expect(onRespond).toHaveBeenCalledWith(expect.objectContaining({ req_id: 'perm_1' }), 'allow_once');
    });
  });

  it('triggers slash command (incl. /btw) and @file mention autocomplete in Composer and blocks .gemini workspaces', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByLabelText('Prompt input')).toBeInTheDocument();
    });

    const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: '/bt', selectionStart: 3 } });
    expect(screen.getByRole('listbox', { name: 'Slash commands' })).toBeInTheDocument();
    expect(screen.getByText('/btw')).toBeInTheDocument();

    fireEvent.change(textarea, { target: { value: '/com', selectionStart: 4 } });
    expect(screen.getByText('/compact')).toBeInTheDocument();

    fireEvent.change(textarea, { target: { value: 'Inspect @sysp', selectionStart: 13 } });
    expect(screen.getByRole('listbox', { name: 'Workspace file mentions' })).toBeInTheDocument();

    // Verify ToS guard blocks adding .gemini folder
    const beforeCount = (useAppStore.getState().projectsByServer['local'] ?? []).length;
    await act(async () => {
      await useAppStore.getState().addProjectPath('C:\\Users\\Rinyi\\.gemini');
    });
    expect((useAppStore.getState().projectsByServer['local'] ?? []).length).toBe(beforeCount);
    expect(useAppStore.getState().toasts.some((t) => t.title.includes('blocked'))).toBe(true);
  });

  it('handles permission approval, proxy mode switch, MCP toggle, and Swarm drill-down', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByText('High Risk')).toBeInTheDocument();
    });

    // Approve pending permission -> clears pending list
    fireEvent.click(screen.getByRole('button', { name: 'Allow Once' }));
    await waitFor(() => {
      expect(useAppStore.getState().pendingPermissions).toHaveLength(0);
    });

    // Switch proxy mode to direct and back
    await act(async () => {
      await useAppStore.getState().updateProxyConfig({ mode: 'direct' });
    });
    expect(useAppStore.getState().servers[0].proxyStatus?.mode).toBe('direct');

    // Toggle MCP server enabled state
    const firstMcp = useAppStore.getState().mcpServers[0];
    await act(async () => {
      await useAppStore.getState().toggleMcpServer(firstMcp.name, !firstMcp.enabled);
    });
    expect(useAppStore.getState().mcpServers[0].enabled).toBe(!firstMcp.enabled);

    // Drill down into Swarm worker and return to parent
    await act(async () => {
      await useAppStore.getState().selectSession('local', 'sess_worker_rust', {
        asChildOf: { serverId: 'local', sessionId: 'sess_proxy_01', title: 'Parent Thread' },
        title: '@desktop-rust',
      });
    });
    expect(useAppStore.getState().parentBreadcrumb?.sessionId).toBe('sess_proxy_01');
    expect(screen.getByText(/Return to Parent Thread/i)).toBeInTheDocument();

    await act(async () => {
      await useAppStore.getState().returnToParentSession();
    });
    expect(useAppStore.getState().activeSessionId).toBe('sess_proxy_01');
    expect(useAppStore.getState().parentBreadcrumb).toBeNull();
  });

  it('renders Ready-to-Type Draft Canvas with No Project + docked workspace picker and auto-creates thread on Enter', async () => {
    window.localStorage.setItem(
      LAST_PROJECT_STORAGE_KEY,
      JSON.stringify({ local: 'proj_api' })
    );
    window.history.replaceState({}, '', '/?demo=1&theme=light&draft=1');

    render(<App />);

    await waitFor(() => {
      expect(screen.getByTestId('draft-canvas')).toBeInTheDocument();
    });

    // Dedicated No Project group in unified project sidebar
    expect(screen.getByRole('button', { name: 'No Project' })).toBeInTheDocument();

    // Workspace Target Selector inside docked context strip restores persisted last project ("cloud-gateway")
    const targetBtn = screen.getByRole('button', { name: 'Workspace target' });
    expect(targetBtn).toHaveTextContent('cloud-gateway');

    const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;
    expect(textarea).not.toBeDisabled();

    // Switch Workspace Target to "No Project" via the picker popover
    fireEvent.click(targetBtn);
    const listbox = screen.getByRole('listbox', { name: 'Select workspace target' });
    expect(within(listbox).getByText('+ Open Local Folder…')).toBeInTheDocument();
    fireEvent.click(within(listbox).getByRole('option', { name: /No Project/i }));

    expect(targetBtn).toHaveTextContent('No Project');
    expect(useAppStore.getState().draftProjectId).toBe(PROJECT_FILTER_NONE);

    // Toggle --sandbox via the clean '+' composer actions menu
    fireEvent.click(screen.getByRole('button', { name: 'Composer actions' }));
    const sandboxItem = screen.getByRole('menuitemcheckbox', { name: 'Sandbox' });
    fireEvent.click(sandboxItem);
    expect(sandboxItem).toHaveAttribute('aria-checked', 'true');

    fireEvent.change(textarea, { target: { value: 'Hello from zero-session draft!' } });
    fireEvent.keyDown(textarea, { key: 'Enter', shiftKey: false });

    await waitFor(() => {
      expect(useAppStore.getState().activeSessionId).not.toBeNull();
    });

    const newSid = useAppStore.getState().activeSessionId!;
    const created = (useAppStore.getState().sessionsByServer['local'] ?? []).find(
      (s) => s.session_id === newSid
    );
    expect(created).toBeDefined();
    expect(created?.project_id).toBe('');
    expect(created?.pool).toBe('sandbox');
    expect(useAppStore.getState().lastProjectByServer['local']).toBe(PROJECT_FILTER_NONE);

    // Active session shows read-only workspace badge ("No Project")
    expect(screen.getByTestId('active-workspace-badge')).toHaveTextContent('No Project');

    // Clicking "新聊天" enters Draft Canvas immediately & focuses textarea
    fireEvent.click(screen.getByRole('button', { name: /^New$/i }));
    await waitFor(() => {
      expect(screen.getByTestId('draft-canvas')).toBeInTheDocument();
    });
    expect(useAppStore.getState().activeSessionId).toBeNull();
    expect(useAppStore.getState().draftProjectId).toBe(PROJECT_FILTER_NONE);
    expect(document.activeElement).toBe(textarea);
  });

  it('pastes browser and native Win32 clipboard images with thumbnail previews and opens frosted lightbox', async () => {
    const origCreate = URL.createObjectURL;
    const origRevoke = URL.revokeObjectURL;
    URL.createObjectURL = vi.fn().mockReturnValue('blob:test-img-preview');
    URL.revokeObjectURL = vi.fn();

    try {
      window.history.replaceState({}, '', '/?demo=1&theme=light&draft=1');
      render(<App />);
      await waitFor(() => {
        expect(screen.getByTestId('draft-canvas')).toBeInTheDocument();
      });

      const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;

      // 1. Plain text paste MUST NOT trigger native clipboard fallback
      const nativeSpy = vi.spyOn(tauri, 'readClipboardAttachments').mockResolvedValue([
        {
          file_name: 'pasted-image-20261201-171000.png',
          mime_type: 'image/png',
          base64_data: btoa('\x89PNG\r\n\x1a\n'),
          file_path: null,
        },
      ]);

      fireEvent.paste(textarea, {
        clipboardData: {
          getData: (t: string) => (t === 'text/plain' ? 'plain text paste' : ''),
          items: [{ kind: 'string', type: 'text/plain', getAsFile: () => null }],
          files: [],
        },
      });
      expect(nativeSpy).not.toHaveBeenCalled();

      // 2. Native clipboard fallback fires when WebView2 delivers no files and no plain text
      fireEvent.paste(textarea, {
        clipboardData: {
          getData: () => '',
          items: [],
          files: [],
        },
      });

      await waitFor(() => {
        expect(nativeSpy).toHaveBeenCalledTimes(1);
        expect(screen.getByTestId('staged-attachment-chip')).toBeInTheDocument();
      });

      const thumb = within(screen.getByTestId('staged-attachment-chip')).getByRole('img');
      expect(thumb).toHaveAttribute('src', 'blob:test-img-preview');

      fireEvent.click(thumb);
      const lightbox = await screen.findByTestId('image-lightbox');
      expect(lightbox).toBeInTheDocument();
      expect(within(lightbox).getByRole('button', { name: 'Zoom in' })).toBeInTheDocument();
      expect(within(lightbox).getByRole('button', { name: 'Download image' })).toBeInTheDocument();
      expect(within(lightbox).getByRole('button', { name: 'Close preview' })).toBeInTheDocument();
    } finally {
      URL.createObjectURL = origCreate;
      URL.revokeObjectURL = origRevoke;
    }
  });

  it('opens historical killed Swarm members, displays TPS & Cache analytics, supports Allow All Bypass, and anchors toasts top-right', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByText('High Risk')).toBeInTheDocument();
    });

    // 1. PermissionBar Allow All in Session -> requires inline 2-step confirmation, then enables bypass
    fireEvent.click(screen.getByRole('button', { name: 'Allow All in Session' }));
    fireEvent.click(screen.getByRole('button', { name: 'Confirm Allow All' }));
    await waitFor(() => {
      expect(useAppStore.getState().pendingPermissions).toHaveLength(0);
      expect(screen.getByTestId('allow-all-pill')).toBeInTheDocument();
    });
    const toastHost = screen.getByTestId('toast-host');
    expect(toastHost.className).toContain('top-14');
    expect(toastHost.className).toContain('right-4');
    expect(toastHost.className).not.toContain('bottom-');

    // 2. Context & Performance popover displays Performance & Cache metrics
    fireEvent.click(screen.getByRole('button', { name: 'Context and performance analytics' }));
    const popover = await screen.findByTestId('context-popover');
    expect(within(popover).getByText('Performance & Cache')).toBeInTheDocument();
    expect(within(popover).getByText('157.6')).toBeInTheDocument();
    expect(within(popover).getByText('420ms')).toBeInTheDocument();
    expect(within(popover).getByText('79.9%')).toBeInTheDocument();

    // 3. Switch to sess_mobile_02 -> shows per-turn TPS & Cache footer on completed agent message
    await act(async () => {
      await useAppStore.getState().selectSession('local', 'sess_mobile_02');
    });
    await waitFor(() => {
      const footer = screen.getByTestId('turn-metrics-footer');
      expect(footer).toHaveTextContent('157.6 tok/s');
      expect(footer).toHaveTextContent('Cache 81.8% (9.2K read)');
    });

    // 4. Switch back to sess_proxy_01, open Swarm tab, and click historical KILLED member card!
    await act(async () => {
      await useAppStore.getState().selectSession('local', 'sess_proxy_01');
      useAppStore.getState().setRightPaneOpen(true);
    });
    const swarmTab = await screen.findByRole('button', { name: 'Swarm' });
    fireEvent.click(swarmTab);
    const killedCard = await screen.findByTestId('swarm-member-proxy-audit');
    expect(within(killedCard).getByText('killed')).toBeInTheDocument();
    fireEvent.click(killedCard);

    // Subagent transcript opens INSIDE the Swarm panel; main canvas stays on the parent thread
    const panel = await screen.findByTestId('child-transcript-panel');
    expect(within(panel).getAllByText('@proxy-audit').length).toBeGreaterThan(0);
    expect(useAppStore.getState().activeSessionId).toBe('sess_proxy_01');
    expect(useAppStore.getState().parentBreadcrumb).toBeNull();
    expect(useAppStore.getState().childInspector?.sessionId).toBe('sess_worker_audit');
    expect(useAppStore.getState().childSessionRegistry.local?.sess_worker_audit).toBe('sess_proxy_01');

    // Child never appears as a top-level thread in the left sidebar
    const sidebar = screen.getByRole('complementary', { name: 'Threads sidebar' });
    expect(within(sidebar).queryByText('@proxy-audit')).toBeNull();

    // Back returns to the roster
    fireEvent.click(within(panel).getByRole('button', { name: 'Back to Swarm roster' }));
    expect(await screen.findByTestId('swarm-member-proxy-audit')).toBeInTheDocument();
  });

  it('enforces single-row Codex composer with unified Model+Thinking picker, zero native selects, and 1-click queued send', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('composer-bottom-bar')).toBeInTheDocument();
    });

    const bottomBar = screen.getByTestId('composer-bottom-bar');
    // Strictly single-row (flex-nowrap), zero native <select> elements, no Queue|Interrupt toggle!
    expect(bottomBar.className).toContain('flex-nowrap');
    expect(bottomBar.querySelectorAll('select')).toHaveLength(0);
    expect(within(bottomBar).queryByRole('button', { name: 'Queue' })).toBeNull();
    expect(within(bottomBar).queryByRole('button', { name: 'Interrupt' })).toBeNull();

    // Unified Model + Thinking picker opens both Model list and segmented Thinking bar
    const modelTrigger = screen.getByTestId('model-thinking-trigger');
    fireEvent.click(modelTrigger);
    const modelPopover = screen.getByTestId('model-thinking-popover');
    expect(within(modelPopover).getByTestId('thinking-segmented-bar')).toBeInTheDocument();

    // Switch thinking level inside unified popover
    const highBtn = within(modelPopover).getByRole('button', { name: /High/i });
    fireEvent.click(highBtn);
    await waitFor(() => {
      const active = (useAppStore.getState().sessionsByServer['local'] ?? []).find(
        (s) => s.session_id === 'sess_proxy_01'
      );
      expect(active?.thinking_level).toBe('high');
    });

    // Queued prompt strip shows 1-click "立即发送" button and dispatches immediately
    const sendNowBtn = await screen.findByTestId('send-queued-now-q_demo_1');
    expect(sendNowBtn).toHaveTextContent('立即发送');
    fireEvent.click(sendNowBtn);
    await waitFor(() => {
      expect(useAppStore.getState().queuedPromptsBySession['local::sess_proxy_01']).toHaveLength(0);
    });
  });

  it('supports Stage 2 Rewind, inline Edit & Resend, Fork + Branch Switcher, and /btw side-question card', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByLabelText('Prompt input')).toBeInTheDocument();
    });

    // Switch to sess_mobile_02 which has clean user + agent messages
    await act(async () => {
      await useAppStore.getState().selectSession('local', 'sess_mobile_02');
    });

    const textarea = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;

    // 1. /btw side-question renders floating BTW card without mutating main chat items
    const beforeItemsLen = (useAppStore.getState().chatItemsBySession['local::sess_mobile_02'] ?? []).length;
    fireEvent.change(textarea, { target: { value: '/btw 代理端口是多少？' } });
    fireEvent.keyDown(textarea, { key: 'Enter', shiftKey: false });

    const btwCard = await screen.findByTestId('btw-card');
    expect(within(btwCard).getByText('代理端口是多少？')).toBeInTheDocument();
    await waitFor(() => {
      expect(within(btwCard).getByText(/侧边快答/)).toBeInTheDocument();
    });
    expect(useAppStore.getState().chatItemsBySession['local::sess_mobile_02']).toHaveLength(beforeItemsLen);

    fireEvent.click(within(btwCard).getByRole('button', { name: 'Dismiss BTW answer' }));
    await waitFor(() => {
      expect(screen.queryByTestId('btw-card')).toBeNull();
    });

    // 2. Fork from user message -> switches to new branch & displays Branch Switcher with 2 branches
    const forkBtn = screen.getAllByRole('button', { name: '从此消息创建分支' })[0];
    fireEvent.click(forkBtn);
    await waitFor(() => {
      expect(useAppStore.getState().activeSessionId).not.toBe('sess_mobile_02');
    });

    const branchTriggers = screen.getAllByTestId('branch-switcher-trigger');
    expect(branchTriggers.length).toBeGreaterThanOrEqual(1);
    expect(branchTriggers[0]).toHaveTextContent('分支 (2)');

    // Open branch switcher and switch back to original session
    fireEvent.click(branchTriggers[0]);
    const branchPopover = screen.getByTestId('branch-switcher-popover');
    fireEvent.click(within(branchPopover).getByText('主线'));
    await waitFor(() => {
      expect(useAppStore.getState().activeSessionId).toBe('sess_mobile_02');
    });

    // 3. Inline Edit & Resend user message -> opens edit textarea and re-sends updated prompt
    const editBtn = screen.getAllByRole('button', { name: '修改消息' })[0];
    fireEvent.click(editBtn);
    const editBox = screen.getByLabelText('Edit message') as HTMLTextAreaElement;
    fireEvent.change(editBox, { target: { value: 'Edited prompt text' } });
    fireEvent.click(screen.getByRole('button', { name: '保存并重发' }));
    await waitFor(() => {
      const items = useAppStore.getState().chatItemsBySession['local::sess_mobile_02'] ?? [];
      expect(items.some((i) => i.kind === 'user_message' && i.text === 'Edited prompt text')).toBe(true);
    });

    // 4. Rewind user message -> restores its text directly into the Composer textarea!
    const rewindBtn = screen.getAllByRole('button', { name: '回退到此消息' })[0];
    fireEvent.click(rewindBtn);
    await waitFor(() => {
      expect(textarea.value).toBe('Edited prompt text');
    });
  });

  it('hides spinner and displays parked badge when coordinator is parked waiting on subagents', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
    });

    // Mark sess_proxy_01 as idle & parked_waiting_subagents (and clear permissions + remote running)
    act(() => {
      const st = useAppStore.getState();
      useAppStore.setState({
        pendingPermissions: [],
        parkedBySession: { ...st.parkedBySession, 'local::sess_proxy_01': true },
        sessionsByServer: {
          local: (st.sessionsByServer.local ?? []).map((s) =>
            s.session_id === 'sess_proxy_01'
              ? { ...s, status: 'idle', parked_waiting_subagents: true }
              : { ...s, status: 'idle' }
          ),
          srv_linux_gpu: (st.sessionsByServer.srv_linux_gpu ?? []).map((s) => ({
            ...s,
            status: 'idle',
          })),
        },
      });
    });

    await waitFor(() => {
      expect(screen.getByTestId('parked-subagents-badge')).toHaveTextContent('等待子代理响应');
    });
    // No spinning operation-group spinner and no active running pill in Titlebar!
    expect(screen.queryByTestId('opgroup-spinner')).toBeNull();
    expect(screen.queryByTestId('live-activity-pill')).toBeNull();
  });

  it('reflects and persists most recently used model & thinking intensity in zero-session draft canvas and new conversations', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('model-thinking-trigger')).toBeInTheDocument();
    });

    // 1. Change model & thinking intensity in an existing session
    fireEvent.click(screen.getByTestId('model-thinking-trigger'));
    const popover = screen.getByTestId('model-thinking-popover');
    fireEvent.click(within(popover).getByRole('option', { name: /Gemini 2\.5 Pro/i }));
    fireEvent.click(within(popover).getByRole('button', { name: /High/i }));
    await waitFor(() => {
      expect(useAppStore.getState().lastModelConfigByServer['local']).toEqual({
        model: 'gemini-2.5-pro',
        thinking_level: 'high',
      });
    });

    // 2. Start a zero-session draft canvas -> Composer reflects the most recently used model & thinking
    act(() => {
      useAppStore.getState().startNewDraft();
    });
    await waitFor(() => {
      expect(screen.getByTestId('draft-canvas')).toBeInTheDocument();
    });
    const draftTrigger = screen.getByTestId('model-thinking-trigger');
    expect(draftTrigger).toHaveTextContent('Gemini 2.5 Pro');
    expect(draftTrigger).toHaveTextContent('High');
    expect(draftTrigger).not.toHaveTextContent('深度');

    // 3. Adjust thinking in draft canvas to Low and send a message -> new session inherits Gemini 2.5 Pro + Low
    fireEvent.click(draftTrigger);
    fireEvent.click(within(screen.getByTestId('model-thinking-popover')).getByRole('button', { name: /Low/i }));

    const textarea = screen.getByLabelText('Prompt input');
    fireEvent.change(textarea, { target: { value: 'Hello from recent model draft' } });
    fireEvent.keyDown(textarea, { key: 'Enter', shiftKey: false });

    await waitFor(() => {
      const sid = useAppStore.getState().activeSessionId;
      expect(sid).toBeTruthy();
      const created = (useAppStore.getState().sessionsByServer['local'] ?? []).find(
        (s) => s.session_id === sid
      );
      expect(created?.model).toBe('gemini-2.5-pro');
      expect(created?.thinking_level).toBe('low');
    });
  });

  it('renders pendingDraftMessage in ChatCanvas for the active server while activeSessionId is null', () => {
    useAppStore.setState({
      demoMode: false,
      activeServerId: 'local',
      activeSessionId: null,
      servers: [
        {
          id: 'local',
          isLocal: true,
          name: 'This PC',
          baseUrl: 'http://127.0.0.1:18787',
          remoteUrl: '',
          token: 'tok',
          bypassProxy: true,
          pairingUri: '',
          connectionState: 'connected',
          latencyMs: 1,
          platform: 'windows/amd64',
          info: null,
          proxyStatus: null,
          lastAckedSeq: 0,
          error: null,
        },
      ],
      sessionsByServer: { local: [] },
      projectsByServer: { local: [] },
      pendingDraftMessage: {
        serverId: 'local',
        localId: 'opt_render_1',
        text: 'Visible before create resolves',
        attachments: [],
        timestamp: '2026-12-02T00:00:00Z',
      },
    });

    render(<ChatCanvas />);
    expect(screen.queryByTestId('draft-canvas')).not.toBeInTheDocument();
    expect(screen.getByText('Visible before create resolves')).toBeInTheDocument();

    // Pending draft for another server must not leak onto the current server canvas
    act(() => {
      useAppStore.setState({ activeServerId: 'remote_1' });
    });
    expect(screen.getByTestId('draft-canvas')).toBeInTheDocument();
    expect(screen.queryByText('Visible before create resolves')).not.toBeInTheDocument();
  });

  it('triggers debounced prewarm when NewSessionModal opens or changes project/sandbox and cancels on unmount', async () => {
    vi.useFakeTimers();
    try {
      const prewarmSpy = vi.spyOn(bridgeClient, 'prewarmSession').mockResolvedValue({});
      useAppStore.setState({
        demoMode: false,
        activeServerId: 'local',
        activeSessionId: 'sess_existing',
        draftProjectId: PROJECT_FILTER_NONE,
        selectedProjectFilter: '__all__',
        servers: [
          {
            id: 'local',
            isLocal: true,
            name: 'This PC',
            baseUrl: 'http://127.0.0.1:18787',
            remoteUrl: '',
            token: 'tok',
            bypassProxy: true,
            pairingUri: '',
            connectionState: 'connected',
            latencyMs: 1,
            platform: 'windows/amd64',
            info: null,
            proxyStatus: null,
            lastAckedSeq: 0,
            error: null,
          },
        ],
        projectsByServer: {
          local: [
            { id: 'proj_x', name: 'Proj X', path: 'C:\\x', git_branch: 'main', dirty_count: 0, active_sessions: 0 },
          ],
        },
      });

      const { unmount } = render(<NewSessionModal />);
      await act(async () => {
        await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      });
      expect(prewarmSpy).toHaveBeenCalledTimes(1);
      expect(prewarmSpy).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'local' }), '', false);

      fireEvent.change(screen.getByLabelText(/Primary Workspace/i), { target: { value: 'proj_x' } });
      fireEvent.click(screen.getByRole('switch', { name: 'Sandbox mode' }));
      await act(async () => {
        await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      });
      expect(prewarmSpy).toHaveBeenCalledTimes(2);
      expect(prewarmSpy).toHaveBeenLastCalledWith(expect.objectContaining({ id: 'local' }), 'proj_x', true);

      // Changing option and closing before debounce cancels the pending timer
      fireEvent.click(screen.getByRole('switch', { name: 'Sandbox mode' }));
      unmount();
      await act(async () => {
        await vi.advanceTimersByTimeAsync(DRAFT_PREWARM_DEBOUNCE_MS);
      });
      expect(prewarmSpy).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });
});
