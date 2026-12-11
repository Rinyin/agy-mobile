import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from '../../App';
import { useAppStore } from '../../state/useAppStore';

describe('CommandPalette & ShortcutCheatsheetModal integration', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    useAppStore.setState({ activeModal: null });
    window.localStorage.clear();
    window.history.replaceState({}, '', '/?demo=1&theme=light');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('opens Quick File Open via Ctrl+P, supports prefix chips, IME Enter guard, and >18 results', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
      expect(useAppStore.getState().activeSessionId).toBeTruthy();
    });

    // Seed 30 workspace files to prove the old 18-item cap is gone
    const manyFiles = Array.from({ length: 30 }, (_, i) => `src/modules/feature_${i + 1}.ts`);
    act(() => {
      useAppStore.setState({ workspaceFileIndex: manyFiles });
    });

    // Ctrl+P opens Command Palette directly in Files scope (lazy-loaded chunk)
    fireEvent.keyDown(window, { key: 'p', code: 'KeyP', ctrlKey: true });
    const dialog = await screen.findByRole('dialog', { name: 'Command Palette' });
    expect(dialog).toBeInTheDocument();

    const filesTab = within(dialog).getByRole('tab', { name: /Files/i });
    expect(filesTab).toHaveAttribute('aria-selected', 'true');
    expect(within(dialog).getByTestId('palette-result-count')).toHaveTextContent('30 results');
    expect(within(dialog).getAllByRole('option')).toHaveLength(30);

    // IME composition Enter MUST NOT execute the active option or close palette
    const searchInput = within(dialog).getByLabelText('Command palette search');
    fireEvent.keyDown(searchInput, { key: 'Enter', isComposing: true, keyCode: 229 });
    expect(screen.getByRole('dialog', { name: 'Command Palette' })).toBeInTheDocument();

    // Typing `>` switches scope to Commands
    fireEvent.change(searchInput, { target: { value: '>shortcuts' } });
    const commandsTab = within(dialog).getByRole('tab', { name: /Commands/i });
    expect(commandsTab).toHaveAttribute('aria-selected', 'true');

    // Pressing Enter (non-IME) runs "Open Keyboard Shortcuts Cheatsheet"
    fireEvent.keyDown(searchInput, { key: 'Enter' });
    expect(screen.queryByRole('dialog', { name: 'Command Palette' })).not.toBeInTheDocument();
    expect(await screen.findByRole('dialog', { name: 'Keyboard Shortcuts' })).toBeInTheDocument();
  });

  it('opens ShortcutCheatsheetModal with "?" outside inputs, filters shortcuts, and closes cleanly on Esc', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
      expect(useAppStore.getState().activeSessionId).toBeTruthy();
    });

    // '?' when focus is on body opens shortcuts modal
    fireEvent.keyDown(document.body, { key: '?', code: 'Slash', shiftKey: true });
    const modal = await screen.findByRole('dialog', { name: 'Keyboard Shortcuts' });
    expect(modal).toBeInTheDocument();

    const filterInput = within(modal).getByLabelText('Filter keyboard shortcuts');
    fireEvent.change(filterInput, { target: { value: 'terminal' } });
    expect(within(modal).getByText('Toggle Terminal Drawer')).toBeInTheDocument();
    expect(within(modal).queryByText('Open Settings')).not.toBeInTheDocument();

    // IME Esc inside filter input must not close modal
    fireEvent.keyDown(filterInput, { key: 'Escape', isComposing: true, keyCode: 229 });
    expect(screen.getByRole('dialog', { name: 'Keyboard Shortcuts' })).toBeInTheDocument();

    // Normal Esc closes modal
    fireEvent.keyDown(filterInput, { key: 'Escape' });
    expect(screen.queryByRole('dialog', { name: 'Keyboard Shortcuts' })).not.toBeInTheDocument();
  });

  it('guards local DOM dialogs in noModal, syncs Mod+Shift+G to git sub-tab, dispatches tern:open-find, skips archived threads, and expands snippets', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
      expect(useAppStore.getState().activeSessionId).toBeTruthy();
    });

    // 1. Mod+F dispatches `tern:open-find` when session is active
    const findSpy = vi.fn();
    window.addEventListener('tern:open-find', findSpy);
    fireEvent.keyDown(window, { key: 'f', code: 'KeyF', ctrlKey: true });
    expect(findSpy).toHaveBeenCalledTimes(1);
    window.removeEventListener('tern:open-find', findSpy);

    // 2. Mod+Shift+G switches rightPaneFilesSubTab to 'git' and opens right pane
    act(() => {
      useAppStore.setState({ rightPaneOpen: false, rightPaneFilesSubTab: 'files' });
    });
    fireEvent.keyDown(window, { key: 'G', code: 'KeyG', ctrlKey: true, shiftKey: true });
    expect(useAppStore.getState().rightPaneOpen).toBe(true);
    expect(useAppStore.getState().rightPaneTab).toBe('files');
    expect(useAppStore.getState().rightPaneFilesSubTab).toBe('git');

    // 3. Local-state DOM dialog (`role="dialog"`) blocks `noModal` shortcuts like Mod+N
    const localDialog = document.createElement('div');
    localDialog.setAttribute('role', 'dialog');
    document.body.appendChild(localDialog);
    const activeBefore = useAppStore.getState().activeSessionId;
    fireEvent.keyDown(window, { key: 'n', code: 'KeyN', ctrlKey: true });
    expect(useAppStore.getState().activeSessionId).toBe(activeBefore);
    localDialog.remove();

    // 4. Alt+ArrowDown skips archived sessions, and CommandPalette hides archived threads until searched
    const curSessions = useAppStore.getState().sessionsByServer['local'] ?? [];
    const archivedStub = {
      ...curSessions[0],
      session_id: 'sess_archived_skip',
      title: 'Archived Secret Thread',
      archived: true,
    };
    const selectSpy = vi.spyOn(useAppStore.getState(), 'selectSession').mockResolvedValue(undefined);
    act(() => {
      useAppStore.setState({
        sessionsByServer: {
          ...useAppStore.getState().sessionsByServer,
          local: [curSessions[0], archivedStub],
        },
        activeSessionId: curSessions[0].session_id,
      });
    });
    fireEvent.keyDown(document.body, { key: 'ArrowDown', code: 'ArrowDown', altKey: true });
    expect(selectSpy).not.toHaveBeenCalledWith('local', 'sess_archived_skip');

    // CommandPalette hides archived thread when query is empty, surfaces it when searched
    fireEvent.keyDown(window, { key: 'k', code: 'KeyK', ctrlKey: true });
    const palette = await screen.findByRole('dialog', { name: 'Command Palette' });
    expect(within(palette).queryByText('Archived Secret Thread')).not.toBeInTheDocument();

    const input = within(palette).getByLabelText('Command palette search');
    fireEvent.change(input, { target: { value: 'Archived Secret' } });
    expect(within(palette).getByRole('option', { name: /Archived Secret Thread/i })).toBeInTheDocument();

    // Prompt snippets appear in CommandPalette and expand template vars into Composer textarea
    fireEvent.change(input, { target: { value: '>review-diff' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    await waitFor(() => {
      const composer = screen.getByLabelText('Prompt input') as HTMLTextAreaElement;
      expect(composer.value).toContain('请审查项目');
      expect(composer.value).not.toContain('{{branch}}');
      expect(composer.value).not.toContain('{{project}}');
    });
  });

  it('reveals 1..9 badges after 200ms Alt hold, clears on blur/keyup, and jumps on Alt+Digit2', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
      expect((useAppStore.getState().sessionsByServer['local'] ?? []).length).toBeGreaterThanOrEqual(2);
    });

    vi.useFakeTimers();
    try {
      const selectSpy = vi.spyOn(useAppStore.getState(), 'selectSession').mockResolvedValue(undefined);

      // Hold bare Alt -> badges appear only after 200ms
      fireEvent.keyDown(window, { key: 'Alt', code: 'AltLeft', altKey: true });
      expect(screen.queryByTestId('alt-jump-badge-1')).not.toBeInTheDocument();

      act(() => {
        vi.advanceTimersByTime(210);
      });
      expect(screen.getByTestId('alt-jump-badge-1')).toBeInTheDocument();
      expect(screen.getByTestId('alt-jump-badge-2')).toBeInTheDocument();

      // Blur immediately hides badges
      fireEvent.blur(window);
      expect(screen.queryByTestId('alt-jump-badge-1')).not.toBeInTheDocument();

      // Hold Alt again and release before 200ms -> never shows
      fireEvent.keyDown(window, { key: 'Alt', code: 'AltLeft', altKey: true });
      act(() => {
        vi.advanceTimersByTime(100);
      });
      fireEvent.keyUp(window, { key: 'Alt', code: 'AltLeft', altKey: false });
      act(() => {
        vi.advanceTimersByTime(200);
      });
      expect(screen.queryByTestId('alt-jump-badge-1')).not.toBeInTheDocument();

      // Alt+Digit2 jumps directly to the 2nd visible thread
      fireEvent.keyDown(window, { key: '2', code: 'Digit2', altKey: true });
      expect(selectSpy).toHaveBeenCalledTimes(1);
    } finally {
      vi.useRealTimers();
    }
  });

  it('debounces cross-session transcript search with abort, dedupe, snippet highlight, and 404 unsupported skip', async () => {
    render(<App />);
    await waitFor(() => {
      expect(screen.getByTestId('workspace-sheet')).toBeInTheDocument();
      expect(useAppStore.getState().activeSessionId).toBeTruthy();
    });

    const signals: AbortSignal[] = [];
    const searchMock = vi.fn().mockImplementation(
      async (_serverId: string, q: string, opts?: { signal?: AbortSignal }) => {
        if (opts?.signal) signals.push(opts.signal);
        return {
          query: q,
          truncated: false,
          results: [
            {
              session_id: 'sess_proxy_01',
              project_id: 'proj_agy',
              title: 'Windows Proxy Sync',
              archived: false,
              pinned: false,
              match_source: 'title' as const,
              seq: 0,
              snippet: 'Windows Proxy Sync',
              updated_at: '2026-12-10T10:00:00Z',
            },
            {
              session_id: 'sess_remote_hit',
              project_id: 'proj_agy',
              title: 'Deep Transcript Thread',
              archived: false,
              pinned: false,
              match_source: 'message' as const,
              seq: 42,
              snippet: 'Found oauth_bypass token check inside transcript',
              updated_at: '2026-12-10T09:00:00Z',
            },
          ],
        };
      }
    );
    const selectSpy = vi.fn().mockResolvedValue(undefined);
    act(() => {
      useAppStore.setState({ searchSessions: searchMock, selectSession: selectSpy });
    });

    fireEvent.keyDown(window, { key: 'k', code: 'KeyK', ctrlKey: true });
    const dialog = await screen.findByRole('dialog', { name: 'Command Palette' });
    const input = within(dialog).getByLabelText('Command palette search');

    vi.useFakeTimers();
    try {

      // 1-char query must NOT invoke searchSessions
      fireEvent.change(input, { target: { value: 'o' } });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(250);
      });
      expect(searchMock).not.toHaveBeenCalled();

      // Rapid typing aborts prior timer/signal and fires only the latest query
      fireEvent.change(input, { target: { value: 'oa' } });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(100);
      });
      fireEvent.change(input, { target: { value: 'oauth_bypass' } });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(250);
      });
      expect(searchMock).toHaveBeenCalledTimes(1);
      expect(searchMock).toHaveBeenCalledWith(
        'local',
        'oauth_bypass',
        expect.objectContaining({ limit: 20, includeArchived: false })
      );

      // Message match renders with snippet & `消息` badge; clicking selects session
      const hitOption = within(dialog).getByRole('option', { name: /Deep Transcript Thread/i });
      expect(hitOption).toHaveTextContent('消息');
      expect(hitOption).toHaveTextContent('oauth_bypass');
      fireEvent.click(hitOption);
      expect(selectSpy).toHaveBeenCalledWith('local', 'sess_remote_hit');

      // When server marks sessionSearch unsupported, palette skips remote calls silently
      searchMock.mockClear();
      act(() => {
        useAppStore.setState({
          unsupportedCapabilitiesByServer: { local: { sessionSearch: true } },
        });
      });
      fireEvent.keyDown(window, { key: 'k', code: 'KeyK', ctrlKey: true });
      const dialog2 = screen.getByRole('dialog', { name: 'Command Palette' });
      const input2 = within(dialog2).getByLabelText('Command palette search');
      fireEvent.change(input2, { target: { value: 'anything' } });
      await act(async () => {
        await vi.advanceTimersByTimeAsync(250);
      });
      expect(searchMock).not.toHaveBeenCalled();
    } finally {
      vi.useRealTimers();
    }
  });
});
