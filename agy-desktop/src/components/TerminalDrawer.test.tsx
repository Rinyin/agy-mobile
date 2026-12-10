import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as tauri from '../api/tauri';
import { useAppStore } from '../state/useAppStore';

const mockFit = vi.fn();
const mockFocus = vi.fn();
const mockClear = vi.fn();
const mockWrite = vi.fn();
const mockWriteln = vi.fn();
const mockDispose = vi.fn();
const mockGetSelection = vi.fn(() => '');
let mockBufferLines: string[] = [];

vi.mock('@xterm/xterm', () => {
  class MockTerminal {
    cols = 100;
    rows = 24;
    options: Record<string, unknown>;
    buffer = {
      active: {
        get length() {
          return mockBufferLines.length;
        },
        getLine: (index: number) =>
          index >= 0 && index < mockBufferLines.length
            ? {
                isWrapped: false,
                translateToString: () => mockBufferLines[index],
              }
            : undefined,
      },
    };
    constructor(opts: Record<string, unknown> = {}) {
      this.options = { ...opts };
    }
    loadAddon() {}
    open() {}
    onData() {
      return { dispose: () => {} };
    }
    getSelection = mockGetSelection;
    write = mockWrite;
    writeln = mockWriteln;
    clear = mockClear;
    focus = mockFocus;
    dispose = mockDispose;
  }
  return { Terminal: MockTerminal };
});

vi.mock('@xterm/addon-fit', () => {
  class MockFitAddon {
    fit = mockFit;
  }
  return { FitAddon: MockFitAddon };
});

import { MAX_PTY_SESSIONS, TerminalDrawer } from './TerminalDrawer';

describe('TerminalDrawer ConPTY lifecycle & leak guards', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockGetSelection.mockReturnValue('');
    mockBufferLines = [];
    useAppStore.getState().dispose();
    window.history.replaceState({}, '', '/?demo=1&theme=light');
    useAppStore.setState({
      terminalOpen: true,
      terminalHeight: 240,
      resolvedTheme: 'light',
      servers: [
        {
          id: 'local',
          name: 'This PC',
          isLocal: true,
          baseUrl: 'http://127.0.0.1:18787',
          remoteUrl: '',
          token: 'tok',
          bypassProxy: true,
          connectionState: 'connected',
          latencyMs: null,
          platform: 'windows',
          info: null,
          proxyStatus: null,
          lastAckedSeq: 0,
          pairingUri: '',
          error: null,
        },
      ],
      activeServerId: 'local',
      projectsByServer: {
        local: [
          {
            id: 'proj_1',
            name: 'agy-mobile',
            path: 'C:\\Work\\agy-mobile',
            git_branch: 'dev',
            dirty_count: 0,
            active_sessions: 1,
          },
        ],
      },
      sessionsByServer: { local: [] },
      activeSessionId: null,
      selectedProjectFilter: 'proj_1',
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('keeps ConPTY shell alive when hidden via CSS and re-fits/focuses on re-open without respawning', async () => {
    const spawnSpy = vi.spyOn(tauri, 'ptySpawn').mockResolvedValue({ pty_id: 'pty_alive_1' });
    const killSpy = vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);
    const resizeSpy = vi.spyOn(tauri, 'ptyResize').mockResolvedValue(undefined);
    const rafSpy = vi
      .spyOn(window, 'requestAnimationFrame')
      .mockImplementation((cb: FrameRequestCallback) => {
        cb(0);
        return 1;
      });

    const { unmount } = render(<TerminalDrawer />);

    await waitFor(() => {
      expect(spawnSpy).toHaveBeenCalledTimes(1);
    });

    // Hide drawer -> section uses CSS hidden + aria-hidden, PTY is NOT killed
    act(() => {
      useAppStore.getState().setTerminalOpen(false);
    });

    const drawer = screen.getByLabelText('Interactive Terminal Drawer', { selector: 'section' });
    expect(drawer.className).toContain('hidden');
    expect(drawer).toHaveAttribute('aria-hidden', 'true');
    expect(killSpy).not.toHaveBeenCalled();

    // Switching theme while hidden/open does NOT trigger another ptySpawn
    act(() => {
      useAppStore.setState({ resolvedTheme: 'dark' });
    });
    expect(spawnSpy).toHaveBeenCalledTimes(1);

    // Re-open drawer -> still only 1 ptySpawn, and fit + resize + focus run
    mockFit.mockClear();
    mockFocus.mockClear();
    act(() => {
      useAppStore.getState().setTerminalOpen(true);
    });

    expect(drawer.className).not.toContain('hidden');
    expect(spawnSpy).toHaveBeenCalledTimes(1);
    await waitFor(() => {
      expect(mockFit).toHaveBeenCalled();
      expect(mockFocus).toHaveBeenCalled();
      expect(resizeSpy).toHaveBeenCalledWith('pty_alive_1', 100, 24);
    });

    rafSpy.mockRestore();
    unmount();
    expect(killSpy).toHaveBeenCalledWith('pty_alive_1');
  });

  it('guards against duplicate concurrent ptySpawn calls while spawn is in flight', async () => {
    let resolveSpawn!: (value: { pty_id: string }) => void;
    const spawnSpy = vi.spyOn(tauri, 'ptySpawn').mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveSpawn = resolve;
        })
    );
    const killSpy = vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);

    const { rerender, unmount } = render(<TerminalDrawer />);
    expect(spawnSpy).toHaveBeenCalledTimes(1);

    // Force rapid re-renders before ptySpawn resolves
    rerender(<TerminalDrawer />);
    act(() => {
      useAppStore.setState({ terminalHeight: 280 });
    });
    expect(spawnSpy).toHaveBeenCalledTimes(1);

    await act(async () => {
      resolveSpawn({ pty_id: 'pty_once_1' });
    });
    expect(spawnSpy).toHaveBeenCalledTimes(1);

    unmount();
    expect(killSpy).toHaveBeenCalledWith('pty_once_1');
  });

  it('cleans up late-resolving Tauri PTY event listeners if unmounted before subscribe resolves', async () => {
    const unlistenOut = vi.fn();
    const unlistenExit = vi.fn();
    let resolveOut!: (fn: tauri.UnlistenFn) => void;
    let resolveExit!: (fn: tauri.UnlistenFn) => void;

    vi.spyOn(tauri, 'onPtyOutput').mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveOut = resolve;
        })
    );
    vi.spyOn(tauri, 'onPtyExit').mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveExit = resolve;
        })
    );
    vi.spyOn(tauri, 'ptySpawn').mockResolvedValue({ pty_id: 'pty_late_1' });
    vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);

    const { unmount } = render(<TerminalDrawer />);
    // Unmount BEFORE async listen() promises settle
    unmount();

    await act(async () => {
      resolveOut(unlistenOut);
      resolveExit(unlistenExit);
      await Promise.resolve();
    });

    expect(unlistenOut).toHaveBeenCalledTimes(1);
    expect(unlistenExit).toHaveBeenCalledTimes(1);
  });

  it('enforces MAX_PTY_SESSIONS cap and kills all live tabs cleanly via Kill All', async () => {
    let seq = 0;
    vi.spyOn(tauri, 'ptySpawn').mockImplementation(async () => {
      seq += 1;
      return { pty_id: `pty_${seq}` };
    });
    const killSpy = vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);

    render(<TerminalDrawer />);
    await waitFor(() => {
      expect(seq).toBe(1);
    });

    const addBtn = screen.getByRole('button', { name: 'New terminal tab' });
    for (let i = 1; i < MAX_PTY_SESSIONS; i += 1) {
      fireEvent.click(addBtn);
    }

    await waitFor(() => {
      expect(addBtn).toBeDisabled();
    });
    expect(screen.getByText(`${MAX_PTY_SESSIONS}/${MAX_PTY_SESSIONS}`)).toBeInTheDocument();

    // Kill All kills every spawned live PTY and closes drawer
    const killAllBtn = screen.getByRole('button', { name: 'Kill all terminal tabs' });
    fireEvent.click(killAllBtn);

    expect(killSpy).toHaveBeenCalled();
    expect(useAppStore.getState().terminalOpen).toBe(false);
  });

  it('spawns terminal in draftWorktreePath when composing a draft inside a linked worktree', async () => {
    const wtPath = 'C:\\Work\\agy-mobile\\.worktrees\\feat-ui';
    useAppStore.setState({
      activeSessionId: null,
      draftProjectId: 'proj_1',
      draftWorktreePath: wtPath,
    });
    const spawnSpy = vi.spyOn(tauri, 'ptySpawn').mockResolvedValue({ pty_id: 'pty_wt_1' });
    vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);

    const { unmount } = render(<TerminalDrawer />);
    await waitFor(() => {
      expect(spawnSpy).toHaveBeenCalledWith(expect.objectContaining({ cwd: wtPath }));
    });
    unmount();
  });

  it('sends active xterm selection (with ANSI stripped) to composer and focuses composer', async () => {
    vi.spyOn(tauri, 'ptySpawn').mockResolvedValue({ pty_id: 'pty_sel_1' });
    vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);
    const insertSpy = vi.fn();
    const focusSpy = vi.fn();
    useAppStore.setState({ insertComposerReference: insertSpy, focusComposer: focusSpy });
    mockGetSelection.mockReturnValue('\x1b[31mError: ECONNREFUSED 127.0.0.1:8787\x1b[0m\r\n');

    const { unmount } = render(<TerminalDrawer />);
    await waitFor(() => {
      expect(screen.getByTestId('send-terminal-to-composer')).toBeInTheDocument();
    });

    fireEvent.click(screen.getByTestId('send-terminal-to-composer'));
    expect(insertSpy).toHaveBeenCalledTimes(1);
    const sent = insertSpy.mock.calls[0][0] as string;
    expect(sent).toContain('Terminal (PowerShell');
    expect(sent).toContain('selection');
    expect(sent).toContain('Error: ECONNREFUSED 127.0.0.1:8787');
    expect(sent).not.toContain('\x1b[');
    expect(focusSpy).toHaveBeenCalledTimes(1);
    unmount();
  });

  it('falls back to last 40 non-trailing-empty buffer lines when selection is empty', async () => {
    vi.spyOn(tauri, 'ptySpawn').mockResolvedValue({ pty_id: 'pty_buf_1' });
    vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);
    const insertSpy = vi.fn();
    useAppStore.setState({ insertComposerReference: insertSpy });

    mockGetSelection.mockReturnValue('');
    mockBufferLines = [
      ...Array.from({ length: 50 }, (_, i) => `line-${i + 1}`),
      '',
      '   ',
    ];

    const { unmount } = render(<TerminalDrawer />);
    await waitFor(() => {
      expect(screen.getByTestId('send-terminal-to-composer')).toBeInTheDocument();
    });

    fireEvent.click(screen.getByTestId('send-terminal-to-composer'));
    expect(insertSpy).toHaveBeenCalledTimes(1);
    const sent = insertSpy.mock.calls[0][0] as string;
    expect(sent).toContain('last 40 lines');
    expect(sent).not.toContain('line-10\n');
    expect(sent).toContain('line-11');
    expect(sent).toContain('line-50');
    unmount();
  });

  it('supports double-click inline terminal tab rename with IME guard and Esc cancel', async () => {
    vi.spyOn(tauri, 'ptySpawn').mockResolvedValue({ pty_id: 'pty_ren_1' });
    vi.spyOn(tauri, 'ptyKill').mockResolvedValue(undefined);

    const { unmount } = render(<TerminalDrawer />);
    const tabBtn = screen.getByRole('button', { name: 'PowerShell' });

    // Double-click opens rename input
    fireEvent.doubleClick(tabBtn);
    const input = screen.getByLabelText('Rename terminal tab') as HTMLInputElement;
    fireEvent.change(input, { target: { value: 'API Server' } });

    // IME Enter must NOT commit
    fireEvent.keyDown(input, { key: 'Enter', isComposing: true, keyCode: 229 });
    expect(screen.getByLabelText('Rename terminal tab')).toBeInTheDocument();

    // Non-IME Enter saves custom label
    fireEvent.keyDown(input, { key: 'Enter' });
    expect(screen.getByRole('button', { name: 'API Server' })).toBeInTheDocument();

    // Double-click again + Esc cancels without altering saved label or closing drawer
    fireEvent.doubleClick(screen.getByRole('button', { name: 'API Server' }));
    const input2 = screen.getByLabelText('Rename terminal tab');
    fireEvent.change(input2, { target: { value: 'Discarded' } });
    fireEvent.keyDown(input2, { key: 'Escape' });
    expect(screen.getByRole('button', { name: 'API Server' })).toBeInTheDocument();
    expect(useAppStore.getState().terminalOpen).toBe(true);

    unmount();
  });
});
