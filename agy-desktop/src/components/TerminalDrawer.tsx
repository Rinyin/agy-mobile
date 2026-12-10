import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { FitAddon } from '@xterm/addon-fit';
import { Terminal } from '@xterm/xterm';
import {
  Eraser,
  FolderOpen,
  FolderSync,
  Plus,
  RotateCw,
  Server,
  TerminalSquare,
  Trash2,
  X,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import { resolveEffectiveWorktreePath } from '../lib/worktreePath';
import { PROJECT_FILTER_NONE, useAppStore } from '../state/useAppStore';
import type { ProjectSummary, SessionSummary } from '../types/models';

export const MAX_PTY_SESSIONS = 16;

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];

interface TermTab {
  id: string;
  label: string;
  shell: 'powershell' | 'cmd';
  ptyId: string | null;
  cwd: string | null;
  exited: boolean;
}

function makeTabId(): string {
  return `tab_${Date.now().toString(36)}_${Math.random().toString(36).slice(2, 6)}`;
}

function shortPathLabel(fullPath: string): string {
  const trimmed = fullPath.replace(/[\\/]+$/, '');
  if (!trimmed) return fullPath;
  const parts = trimmed.split(/[\\/]/).filter(Boolean);
  if (parts.length <= 2) return trimmed;
  return `…/${parts.slice(-2).join('/')}`;
}

function escapeShellPath(dir: string, shell: 'powershell' | 'cmd'): string {
  if (shell === 'cmd') {
    const safe = dir.replace(/"/g, '');
    return `cd /d "${safe}"\r`;
  }
  const safe = dir.replace(/'/g, "''");
  return `Set-Location -LiteralPath '${safe}'\r`;
}

export function TerminalDrawer() {
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const terminalHeight = useAppStore((s) => s.terminalHeight);
  const setTerminalOpen = useAppStore((s) => s.setTerminalOpen);
  const pushToast = useAppStore((s) => s.pushToast);
  const resolvedTheme = useAppStore((s) => s.resolvedTheme);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftWorktreePath = useAppStore((s) => s.draftWorktreePath);

  const activeServer = servers.find((s) => s.id === activeServerId);
  const isLocal = activeServer?.isLocal ?? true;

  const cwd = useMemo(() => {
    const sess = sessions.find((s) => s.session_id === activeSessionId);
    const proj =
      (sess?.project_id ? projects.find((p) => p.id === sess.project_id) : undefined) ??
      (!activeSessionId && draftProjectId && draftProjectId !== PROJECT_FILTER_NONE
        ? projects.find((p) => p.id === draftProjectId)
        : undefined) ??
      projects.find((p) => p.id === selectedProjectFilter) ??
      projects[0];
    const effectiveWorktree = resolveEffectiveWorktreePath({
      session: sess,
      projectRoot: proj?.path,
      draftWorktreePath: !activeSessionId ? draftWorktreePath : null,
    });
    if (effectiveWorktree) return effectiveWorktree;
    if (sess?.cwd) return sess.cwd;
    return proj?.path || 'C:\\';
  }, [sessions, activeSessionId, draftProjectId, draftWorktreePath, projects, selectedProjectFilter]);

  const [tabs, setTabs] = useState<TermTab[]>([
    { id: 'tab_1', label: 'PowerShell', shell: 'powershell', ptyId: null, cwd: null, exited: false },
  ]);
  const [activeTabId, setActiveTabId] = useState('tab_1');

  const containerRefs = useRef(new Map<string, HTMLDivElement>());
  const xtermRefs = useRef(new Map<string, { term: Terminal; fit: FitAddon }>());
  const ptyToTabRef = useRef(new Map<string, string>());
  const spawningTabIdsRef = useRef(new Set<string>());
  const unmountedRef = useRef(false);
  const prevOpenRef = useRef(false);

  const tabsRef = useRef(tabs);
  tabsRef.current = tabs;

  const cwdRef = useRef(cwd);
  cwdRef.current = cwd;

  const resolvedThemeRef = useRef(resolvedTheme);
  resolvedThemeRef.current = resolvedTheme;

  const activeTab = tabs.find((t) => t.id === activeTabId) ?? tabs[0];

  // Track real mount/unmount lifecycle and clean up any live PTYs/xterm instances on unmount
  useEffect(() => {
    unmountedRef.current = false;
    return () => {
      unmountedRef.current = true;
      for (const ptyId of ptyToTabRef.current.keys()) {
        void tauri.ptyKill(ptyId).catch(() => {});
      }
      ptyToTabRef.current.clear();
      spawningTabIdsRef.current.clear();
      for (const inst of xtermRefs.current.values()) {
        inst.term.dispose();
      }
      xtermRefs.current.clear();
    };
  }, []);

  // Subscribe to ConPTY output & exit events with async-unlisten leak guard
  useEffect(() => {
    let disposed = false;
    const unlisteners: tauri.UnlistenFn[] = [];

    const register = (promise: Promise<tauri.UnlistenFn>) => {
      void promise
        .then((unlisten) => {
          if (disposed) {
            unlisten();
          } else {
            unlisteners.push(unlisten);
          }
        })
        .catch(() => {
          // ignore listener setup failures in non-Tauri environments
        });
    };

    register(
      tauri.onPtyOutput(({ pty_id, data }) => {
        const tabId = ptyToTabRef.current.get(pty_id);
        if (!tabId) return;
        xtermRefs.current.get(tabId)?.term.write(data);
      })
    );

    register(
      tauri.onPtyExit(({ pty_id, code }) => {
        const tabId = ptyToTabRef.current.get(pty_id);
        if (!tabId) return;
        ptyToTabRef.current.delete(pty_id);
        xtermRefs.current
          .get(tabId)
          ?.term.writeln(`\r\n\x1b[90m[process exited with code ${code ?? 0}]\x1b[0m`);
        setTabs((prev) =>
          prev.map((t) =>
            t.id === tabId && t.ptyId === pty_id ? { ...t, exited: true, ptyId: null } : t
          )
        );
      })
    );

    return () => {
      disposed = true;
      for (const unlisten of unlisteners) {
        unlisten();
      }
      unlisteners.length = 0;
    };
  }, []);

  // Update xterm color theme dynamically when Light/Dark switches (decoupled from spawn effect)
  useEffect(() => {
    const xtermTheme = buildXtermTheme(resolvedTheme);
    for (const { term } of xtermRefs.current.values()) {
      term.options.theme = xtermTheme;
    }
  }, [resolvedTheme]);

  const fitAndResizeTab = useCallback((tabId: string, shouldFocus = false) => {
    const inst = xtermRefs.current.get(tabId);
    if (!inst) return;
    try {
      inst.fit.fit();
    } catch {
      // ignore fit errors when container is hidden/zero-sized
    }
    const curTab = tabsRef.current.find((t) => t.id === tabId);
    if (curTab?.ptyId) {
      void tauri.ptyResize(curTab.ptyId, inst.term.cols, inst.term.rows);
    }
    if (shouldFocus) {
      inst.term.focus();
    }
  }, []);

  // Fit, resize, and restore focus whenever transitioning hidden -> visible
  useEffect(() => {
    const wasOpen = prevOpenRef.current;
    prevOpenRef.current = terminalOpen;
    if (!terminalOpen || !isLocal || !activeTab) return;
    if (!wasOpen) {
      const targetTabId = activeTab.id;
      const rafId = requestAnimationFrame(() => {
        fitAndResizeTab(targetTabId, true);
      });
      return () => cancelAnimationFrame(rafId);
    }
  }, [terminalOpen, isLocal, activeTab?.id, fitAndResizeTab]);

  // Mount xterm & spawn active tab PTY when open on local PC
  useEffect(() => {
    if (!terminalOpen || !isLocal || !activeTab) return;
    const tabId = activeTab.id;
    const tabShell = activeTab.shell;
    const container = containerRefs.current.get(tabId);
    if (!container) return;

    let entry = xtermRefs.current.get(tabId);
    if (!entry) {
      const term = new Terminal({
        fontFamily: '"JetBrains Mono", "Cascadia Code", Consolas, monospace',
        fontSize: 12.5,
        lineHeight: 1.35,
        cursorBlink: true,
        cursorStyle: 'bar',
        theme: buildXtermTheme(resolvedThemeRef.current),
        scrollback: 3000,
      });
      const fit = new FitAddon();
      term.loadAddon(fit);
      term.open(container);
      try {
        fit.fit();
      } catch {
        // container may not be laid out yet
      }

      term.onData((data) => {
        const curTab = tabsRef.current.find((t) => t.id === tabId);
        if (curTab?.ptyId) {
          void tauri.ptyWrite(curTab.ptyId, data);
        }
      });

      entry = { term, fit };
      xtermRefs.current.set(tabId, entry);
    } else {
      try {
        entry.fit.fit();
      } catch {
        // ignore hidden layout fit
      }
    }

    if (!activeTab.ptyId && !activeTab.exited && !spawningTabIdsRef.current.has(tabId)) {
      spawningTabIdsRef.current.add(tabId);
      const cols = Math.max(40, entry.term.cols || 100);
      const rows = Math.max(8, entry.term.rows || 14);
      const spawnCwd = activeTab.cwd || cwdRef.current;

      void tauri
        .ptySpawn({ cwd: spawnCwd, shell: tabShell, cols, rows })
        .then(({ pty_id }) => {
          // Guard against tab closed, shell switched, or component unmounted while spawn was in-flight
          const latestTab = tabsRef.current.find((t) => t.id === tabId);
          if (
            unmountedRef.current ||
            !latestTab ||
            latestTab.ptyId !== null ||
            latestTab.shell !== tabShell
          ) {
            void tauri.ptyKill(pty_id).catch(() => {});
            return;
          }

          ptyToTabRef.current.set(pty_id, tabId);
          setTabs((prev) =>
            prev.map((t) =>
              t.id === tabId ? { ...t, ptyId: pty_id, cwd: spawnCwd, exited: false } : t
            )
          );
        })
        .catch((err) => {
          if (unmountedRef.current) return;
          const msg = (err as Error)?.message || String(err);
          xtermRefs.current.get(tabId)?.term.writeln(`\x1b[31mFailed to spawn terminal: ${msg}\x1b[0m`);
          setTabs((prev) =>
            prev.map((t) => (t.id === tabId ? { ...t, exited: true, ptyId: null } : t))
          );
        })
        .finally(() => {
          spawningTabIdsRef.current.delete(tabId);
        });
    }

    const observer = new ResizeObserver(() => {
      if (!useAppStore.getState().terminalOpen) return;
      fitAndResizeTab(tabId, false);
    });
    observer.observe(container);
    return () => observer.disconnect();
  }, [
    terminalOpen,
    isLocal,
    activeTab?.id,
    activeTab?.ptyId,
    activeTab?.exited,
    activeTab?.shell,
    activeTab?.cwd,
    fitAndResizeTab,
  ]);

  const atSessionLimit = tabs.length >= MAX_PTY_SESSIONS;

  const handleNewTab = (shell: 'powershell' | 'cmd' = 'powershell') => {
    if (tabs.length >= MAX_PTY_SESSIONS) {
      pushToast({
        kind: 'warning',
        title: `Terminal limit reached (${MAX_PTY_SESSIONS})`,
        detail: 'Close an existing terminal tab before opening a new one.',
      });
      return;
    }
    const id = makeTabId();
    const label = shell === 'cmd' ? 'CMD' : 'PowerShell';
    setTabs((prev) => [...prev, { id, label, shell, ptyId: null, cwd: cwdRef.current, exited: false }]);
    setActiveTabId(id);
  };

  const handleCloseTab = (tab: TermTab) => {
    if (tab.ptyId) {
      ptyToTabRef.current.delete(tab.ptyId);
      void tauri.ptyKill(tab.ptyId).catch(() => {});
    }
    const inst = xtermRefs.current.get(tab.id);
    inst?.term.dispose();
    xtermRefs.current.delete(tab.id);
    containerRefs.current.delete(tab.id);

    setTabs((prev) => {
      const next = prev.filter((t) => t.id !== tab.id);
      if (next.length === 0) {
        const freshId = makeTabId();
        setActiveTabId(freshId);
        setTerminalOpen(false);
        return [
          {
            id: freshId,
            label: 'PowerShell',
            shell: 'powershell',
            ptyId: null,
            cwd: null,
            exited: false,
          },
        ];
      }
      if (activeTabId === tab.id) {
        setActiveTabId(next[next.length - 1].id);
      }
      return next;
    });
  };

  const handleKillAllTabs = () => {
    for (const tab of tabsRef.current) {
      if (tab.ptyId) {
        ptyToTabRef.current.delete(tab.ptyId);
        void tauri.ptyKill(tab.ptyId).catch(() => {});
      }
      const inst = xtermRefs.current.get(tab.id);
      inst?.term.dispose();
      xtermRefs.current.delete(tab.id);
      containerRefs.current.delete(tab.id);
    }
    const freshId = makeTabId();
    setTabs([
      {
        id: freshId,
        label: 'PowerShell',
        shell: 'powershell',
        ptyId: null,
        cwd: null,
        exited: false,
      },
    ]);
    setActiveTabId(freshId);
    setTerminalOpen(false);
  };

  const handleRestartActive = async () => {
    if (!activeTab) return;
    if (activeTab.ptyId) {
      ptyToTabRef.current.delete(activeTab.ptyId);
      await tauri.ptyKill(activeTab.ptyId).catch(() => {});
    }
    xtermRefs.current.get(activeTab.id)?.term.clear();
    setTabs((prev) =>
      prev.map((t) =>
        t.id === activeTab.id ? { ...t, ptyId: null, cwd: cwdRef.current, exited: false } : t
      )
    );
  };

  const handleSwitchShell = async (shell: 'powershell' | 'cmd') => {
    if (!activeTab || activeTab.shell === shell) return;
    if (activeTab.ptyId) {
      ptyToTabRef.current.delete(activeTab.ptyId);
      await tauri.ptyKill(activeTab.ptyId).catch(() => {});
    }
    xtermRefs.current.get(activeTab.id)?.term.clear();
    setTabs((prev) =>
      prev.map((t) =>
        t.id === activeTab.id
          ? {
              ...t,
              shell,
              label: shell === 'cmd' ? 'CMD' : 'PowerShell',
              ptyId: null,
              exited: false,
            }
          : t
      )
    );
  };

  const handleSyncFolder = () => {
    if (!activeTab || !isLocal) return;
    const targetCwd = cwdRef.current;
    if (activeTab.ptyId) {
      void tauri.ptyWrite(activeTab.ptyId, escapeShellPath(targetCwd, activeTab.shell));
      setTabs((prev) =>
        prev.map((t) => (t.id === activeTab.id ? { ...t, cwd: targetCwd } : t))
      );
      xtermRefs.current.get(activeTab.id)?.term.focus();
    } else {
      setTabs((prev) =>
        prev.map((t) =>
          t.id === activeTab.id ? { ...t, cwd: targetCwd, ptyId: null, exited: false } : t
        )
      );
    }
  };

  const displayedCwd = activeTab?.cwd || cwd;
  const cwdDiffers = Boolean(isLocal && activeTab?.cwd && activeTab.cwd !== cwd);

  return (
    <section
      style={{ height: terminalHeight }}
      aria-label="Interactive Terminal Drawer"
      aria-hidden={!terminalOpen}
      inert={!terminalOpen ? true : undefined}
      className={`${terminalOpen ? 'flex' : 'hidden'} shrink-0 flex-col border-t border-[var(--border-subtle)] bg-[var(--bg-surface)]`}
    >
      {/* Header Bar */}
      <div className="flex h-9 shrink-0 items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-sidebar)] px-3 select-none">
        <div className="flex min-w-0 items-center gap-1.5">
          <TerminalSquare className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
          <div className="flex items-center gap-1 overflow-x-auto">
            {tabs.map((tab, idx) => (
              <div
                key={tab.id}
                className={`flex shrink-0 items-center gap-1 rounded-md px-2 py-0.5 text-[11.5px] font-medium transition ${
                  tab.id === activeTab?.id
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]'
                }`}
              >
                <button
                  type="button"
                  onClick={() => {
                    setActiveTabId(tab.id);
                    requestAnimationFrame(() => fitAndResizeTab(tab.id, true));
                  }}
                >
                  {tab.label} {tabs.length > 1 ? idx + 1 : ''}
                </button>
                <button
                  type="button"
                  onClick={() => handleCloseTab(tab)}
                  aria-label="Close terminal tab"
                  title="Kill and close tab"
                  className="rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
                >
                  <X className="h-2.5 w-2.5" />
                </button>
              </div>
            ))}
          </div>
          {isLocal && (
            <button
              type="button"
              disabled={atSessionLimit}
              onClick={() => handleNewTab(activeTab?.shell || 'powershell')}
              aria-label="New terminal tab"
              title={
                atSessionLimit
                  ? `Maximum ${MAX_PTY_SESSIONS} terminal tabs reached`
                  : 'New terminal tab'
              }
              className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:cursor-not-allowed disabled:opacity-40"
            >
              <Plus className="h-3.5 w-3.5" />
            </button>
          )}
          {isLocal && atSessionLimit && (
            <span className="shrink-0 rounded bg-[var(--warn-soft)] px-1.5 py-0.5 font-mono text-[10px] font-medium text-[var(--warn)]">
              {tabs.length}/{MAX_PTY_SESSIONS}
            </span>
          )}
        </div>

        <div className="flex shrink-0 items-center gap-1.5">
          {isLocal && activeTab && (
            <>
              <span
                title={displayedCwd}
                data-testid="terminal-cwd-chip"
                className="hidden max-w-[180px] items-center gap-1 truncate rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 font-mono text-[10.5px] text-[var(--ink-muted)] md:inline-flex"
              >
                <FolderOpen className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" />
                <span className="truncate">{shortPathLabel(displayedCwd)}</span>
              </span>

              {cwdDiffers && (
                <button
                  type="button"
                  onClick={handleSyncFolder}
                  title={`Sync terminal directory to ${cwd}`}
                  aria-label="Sync folder"
                  className="inline-flex h-6 items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--accent-soft)] px-2 text-[11px] font-medium text-[var(--accent-ink)] transition hover:opacity-90"
                >
                  <FolderSync className="h-3 w-3" />
                  <span>Sync folder</span>
                </button>
              )}

              <select
                aria-label="Shell"
                value={activeTab.shell}
                onChange={(e) => void handleSwitchShell(e.target.value as 'powershell' | 'cmd')}
                className="h-6 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 text-[11px] text-[var(--ink-secondary)] focus:outline-none"
              >
                <option value="powershell">PowerShell</option>
                <option value="cmd">CMD</option>
              </select>
              <button
                type="button"
                onClick={() => xtermRefs.current.get(activeTab.id)?.term.clear()}
                title="Clear terminal"
                aria-label="Clear terminal"
                className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <Eraser className="h-3.5 w-3.5" />
              </button>
              <button
                type="button"
                onClick={() => void handleRestartActive()}
                title="Restart shell"
                aria-label="Restart shell"
                className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <RotateCw className="h-3.5 w-3.5" />
              </button>
              {tabs.length > 1 && (
                <button
                  type="button"
                  onClick={handleKillAllTabs}
                  title="Kill all terminal tabs"
                  aria-label="Kill all terminal tabs"
                  className="inline-flex h-6 items-center gap-1 rounded-md px-1.5 text-[11px] text-[var(--danger)] transition hover:bg-[var(--danger-soft)]"
                >
                  <Trash2 className="h-3 w-3" />
                  <span className="hidden sm:inline">Kill all</span>
                </button>
              )}
            </>
          )}
          <button
            type="button"
            onClick={() => setTerminalOpen(false)}
            title="Hide terminal (shells stay alive)"
            aria-label="Hide terminal"
            className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      </div>

      {/* Body */}
      {!isLocal ? (
        <div className="flex flex-1 flex-col items-center justify-center gap-1.5 px-4 text-center text-[12.5px] text-[var(--ink-muted)]">
          <Server className="h-5 w-5 text-[var(--ink-faint)]" />
          <span>
            Interactive ConPTY terminal is available for <strong>This PC (Local)</strong> workspaces.
          </span>
          <span className="text-[11.5px] text-[var(--ink-faint)]">
            Commands on remote bridge <code>{activeServer?.name}</code> execute safely via official agy tool calls.
          </span>
        </div>
      ) : (
        <div className="relative min-h-0 flex-1 overflow-hidden bg-[var(--bg-code)] px-3 py-2">
          {tabs.map((tab) => (
            <div
              key={tab.id}
              ref={(el) => {
                if (el) containerRefs.current.set(tab.id, el);
                else containerRefs.current.delete(tab.id);
              }}
              className={`h-full w-full ${tab.id === activeTab?.id ? 'block' : 'hidden'}`}
            />
          ))}
        </div>
      )}
    </section>
  );
}

function buildXtermTheme(resolved: 'light' | 'dark') {
  if (resolved === 'dark') {
    return {
      background: '#1a1a1e',
      foreground: '#ececef',
      cursor: '#6da2ff',
      selectionBackground: 'rgba(109, 162, 255, 0.25)',
      black: '#222226',
      red: '#ea6b6b',
      green: '#46b882',
      yellow: '#e5a93b',
      blue: '#6da2ff',
      magenta: '#c297ff',
      cyan: '#67d4ea',
      white: '#ececef',
    };
  }
  return {
    background: '#f5f4f0',
    foreground: '#1c1b19',
    cursor: '#2d6cdf',
    selectionBackground: 'rgba(45, 108, 223, 0.16)',
    black: '#1c1b19',
    red: '#c93b3b',
    green: '#1f8a5b',
    yellow: '#b77408',
    blue: '#2d6cdf',
    magenta: '#8b3dff',
    cyan: '#0e7490',
    white: '#faf9f7',
  };
}
