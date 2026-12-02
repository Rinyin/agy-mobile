import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../App';
import { PermissionBar } from './PermissionBar';
import {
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

  it('boots in demo mode, switches themes, and opens Command Palette', async () => {
    render(<App />);

    await waitFor(() => {
      expect(screen.getByText('This PC (Local)')).toBeInTheDocument();
      expect(screen.getByText('ubuntu-gpu-01')).toBeInTheDocument();
    });

    expect(document.documentElement.getAttribute('data-theme')).toBe('light');

    // Toggle theme via Titlebar button
    fireEvent.click(screen.getByRole('button', { name: 'Toggle theme' }));
    await waitFor(() => {
      expect(document.documentElement.getAttribute('data-theme')).toBe('dark');
    });

    // Open Command Palette via Ctrl+K
    fireEvent.keyDown(window, { key: 'k', ctrlKey: true });
    expect(screen.getByRole('dialog', { name: 'Command Palette' })).toBeInTheDocument();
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

  it('triggers slash command and @file mention autocomplete in Composer and blocks .gemini workspaces', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByPlaceholderText(/Ask Antigravity anything/i)).toBeInTheDocument();
    });

    const textarea = screen.getByPlaceholderText(/Ask Antigravity anything/i) as HTMLTextAreaElement;
    fireEvent.change(textarea, { target: { value: '/com', selectionStart: 4 } });
    expect(screen.getByRole('listbox', { name: 'Slash commands' })).toBeInTheDocument();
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

  it('renders Ready-to-Type Draft Canvas with No Project + workspace picker and auto-creates thread on Enter', async () => {
    // Seed persisted last project as cloud-gateway (proj_api)
    window.localStorage.setItem(
      LAST_PROJECT_STORAGE_KEY,
      JSON.stringify({ local: 'proj_api' })
    );
    window.history.replaceState({}, '', '/?demo=1&theme=light&draft=1');

    render(<App />);

    await waitFor(() => {
      expect(screen.getByTestId('draft-canvas')).toBeInTheDocument();
    });

    // Sidebar chip is renamed to "No Project" (never "CLI")
    expect(screen.getByRole('button', { name: 'No Project' })).toBeInTheDocument();

    // Workspace Target Selector pill restores persisted last project ("cloud-gateway")
    const targetBtn = screen.getByRole('button', { name: 'Workspace target' });
    expect(targetBtn).toHaveTextContent('cloud-gateway');

    // Composer textarea is immediately enabled and usable in zero-session draft state
    const textarea = screen.getByPlaceholderText(/Ask Antigravity anything/i) as HTMLTextAreaElement;
    expect(textarea).not.toBeDisabled();

    // Switch Workspace Target to "No Project" via the picker popover
    fireEvent.click(targetBtn);
    const listbox = screen.getByRole('listbox', { name: 'Select workspace target' });
    expect(within(listbox).getByText('+ Open Local Folder…')).toBeInTheDocument();
    fireEvent.click(within(listbox).getByRole('option', { name: /No Project/i }));

    expect(targetBtn).toHaveTextContent('No Project');
    expect(useAppStore.getState().draftProjectId).toBe(PROJECT_FILTER_NONE);

    // Toggle --sandbox pill on and type prompt + press Enter -> auto-creates No Project sandbox session!
    const sandboxBtn = screen.getByRole('button', { name: /^Sandbox$/i });
    fireEvent.click(sandboxBtn);
    expect(sandboxBtn).toHaveAttribute('aria-pressed', 'true');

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

    // Clicking "+ New" enters Draft Canvas immediately (no blocking modal) & focuses textarea
    fireEvent.click(screen.getByRole('button', { name: /^New$/i }));
    await waitFor(() => {
      expect(screen.getByTestId('draft-canvas')).toBeInTheDocument();
    });
    expect(useAppStore.getState().activeSessionId).toBeNull();
    expect(useAppStore.getState().draftProjectId).toBe(PROJECT_FILTER_NONE);
    expect(document.activeElement).toBe(textarea);
  });
});
