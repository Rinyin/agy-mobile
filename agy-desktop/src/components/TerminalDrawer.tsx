import { useEffect, useMemo, useRef, useState } from 'react';
import { FitAddon } from '@xterm/addon-fit';
import { Terminal } from '@xterm/xterm';
import { Eraser, Plus, RotateCw, Server, TerminalSquare, X } from 'lucide-react';
import * as tauri from '../api/tauri';
import { PROJECT_FILTER_NONE, useAppStore } from '../state/useAppStore';
import type { ProjectSummary, SessionSummary } from '../types/models';

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];

interface TermTab {
  id: string;
  label: string;
  shell: 'powershell' | 'cmd';
  ptyId: string | null;
  exited: boolean;
}

export function TerminalDrawer() {
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const terminalHeight = useAppStore((s) => s.terminalHeight);
  const setTerminalOpen = useAppStore((s) => s.setTerminalOpen);
  const resolvedTheme = useAppStore((s) => s.resolvedTheme);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const draftProjectId = useAppStore((s) => s.draftProjectId);

  const activeServer = servers.find((s) => s.id === activeServerId);
  const isLocal = activeServer?.isLocal ?? true;

  const cwd = useMemo(() => {
    const sess = sessions.find((s) => s.session_id === activeSessionId);
    if (sess?.cwd) return sess.cwd;
    if (!activeSessionId && draftProjectId && draftProjectId !== PROJECT_FILTER_NONE) {
      const draftProj = projects.find((p) => p.id === draftProjectId);
      if (draftProj?.path) return draftProj.path;
    }
    const proj = projects.find((p) => p.id === selectedProjectFilter) ?? projects[0];
    return proj?.path || 'C:\\';
  }, [sessions, activeSessionId, draftProjectId, projects, selectedProjectFilter]);

  const [tabs, setTabs] = useState<TermTab[]>([
    { id: 'tab_1', label: 'PowerShell', shell: 'powershell', ptyId: null, exited: false },
  ]);
  const [activeTabId, setActiveTabId] = useState('tab_1');

  const containerRefs = useRef(new Map<string, HTMLDivElement>());
  const xtermRefs = useRef(new Map<string, { term: Terminal; fit: FitAddon }>());
  const ptyToTabRef = useRef(new Map<string, string>());

  const activeTab = tabs.find((t) => t.id === activeTabId) ?? tabs[0];

  // Subscribe to ConPTY output & exit events
  useEffect(() => {
    let unOut: tauri.UnlistenFn | undefined;
    let unExit: tauri.UnlistenFn | undefined;
    void (async () => {
      unOut = await tauri.onPtyOutput(({ pty_id, data }) => {
        const tabId = ptyToTabRef.current.get(pty_id);
        if (!tabId) return;
        xtermRefs.current.get(tabId)?.term.write(data);
      });
      unExit = await tauri.onPtyExit(({ pty_id, code }) => {
        const tabId = ptyToTabRef.current.get(pty_id);
        if (!tabId) return;
        xtermRefs.current
          .get(tabId)
          ?.term.writeln(`\r\n\x1b[90m[process exited with code ${code ?? 0}]\x1b[0m`);
        setTabs((prev) =>
          prev.map((t) => (t.id === tabId ? { ...t, exited: true, ptyId: null } : t))
        );
      });
    })();
    return () => {
      unOut?.();
      unExit?.();
    };
  }, []);

  // Update xterm color theme dynamically when Light/Dark switches
  useEffect(() => {
    const xtermTheme = buildXtermTheme(resolvedTheme);
    for (const { term } of xtermRefs.current.values()) {
      term.options.theme = xtermTheme;
    }
  }, [resolvedTheme]);

  // Mount & spawn active tab terminal when open on local PC
  useEffect(() => {
    if (!terminalOpen || !isLocal || !activeTab) return;
    const container = containerRefs.current.get(activeTab.id);
    if (!container) return;

    let entry = xtermRefs.current.get(activeTab.id);
    if (!entry) {
      const term = new Terminal({
        fontFamily: '"JetBrains Mono", "Cascadia Code", Consolas, monospace',
        fontSize: 12.5,
        lineHeight: 1.35,
        cursorBlink: true,
        cursorStyle: 'bar',
        theme: buildXtermTheme(resolvedTheme),
        scrollback: 3000,
      });
      const fit = new FitAddon();
      term.loadAddon(fit);
      term.open(container);
      fit.fit();

      const tabId = activeTab.id;
      term.onData((data) => {
        const curTab = tabsRef.current.find((t) => t.id === tabId);
        if (curTab?.ptyId) {
          void tauri.ptyWrite(curTab.ptyId, data);
        }
      });

      entry = { term, fit };
      xtermRefs.current.set(activeTab.id, entry);
    } else {
      entry.fit.fit();
    }

    if (!activeTab.ptyId && !activeTab.exited) {
      const cols = Math.max(40, entry.term.cols || 100);
      const rows = Math.max(8, entry.term.rows || 14);
      const tabId = activeTab.id;
      void tauri
        .ptySpawn({ cwd, shell: activeTab.shell, cols, rows })
        .then(({ pty_id }) => {
          ptyToTabRef.current.set(pty_id, tabId);
          setTabs((prev) =>
            prev.map((t) => (t.id === tabId ? { ...t, ptyId: pty_id, exited: false } : t))
          );
        })
        .catch((err) => {
          entry?.term.writeln(`\x1b[31mFailed to spawn terminal: ${(err as Error).message}\x1b[0m`);
        });
    }

    const observer = new ResizeObserver(() => {
      const inst = xtermRefs.current.get(activeTab.id);
      if (!inst) return;
      inst.fit.fit();
      const curTab = tabsRef.current.find((t) => t.id === activeTab.id);
      if (curTab?.ptyId) {
        void tauri.ptyResize(curTab.ptyId, inst.term.cols, inst.term.rows);
      }
    });
    observer.observe(container);
    return () => observer.disconnect();
  }, [terminalOpen, isLocal, activeTab?.id, activeTab?.ptyId, activeTab?.exited, activeTab?.shell, cwd, resolvedTheme]);

  const tabsRef = useRef(tabs);
  tabsRef.current = tabs;

  const handleNewTab = (shell: 'powershell' | 'cmd' = 'powershell') => {
    const id = `tab_${Date.now().toString(36)}`;
    const label = shell === 'cmd' ? 'CMD' : 'PowerShell';
    setTabs((prev) => [...prev, { id, label, shell, ptyId: null, exited: false }]);
    setActiveTabId(id);
  };

  const handleCloseTab = (tab: TermTab) => {
    if (tab.ptyId) {
      void tauri.ptyKill(tab.ptyId);
      ptyToTabRef.current.delete(tab.ptyId);
    }
    const inst = xtermRefs.current.get(tab.id);
    inst?.term.dispose();
    xtermRefs.current.delete(tab.id);

    setTabs((prev) => {
      const next = prev.filter((t) => t.id !== tab.id);
      if (next.length === 0) {
        setTerminalOpen(false);
        return [{ id: `tab_${Date.now().toString(36)}`, label: 'PowerShell', shell: 'powershell', ptyId: null, exited: false }];
      }
      if (activeTabId === tab.id) {
        setActiveTabId(next[next.length - 1].id);
      }
      return next;
    });
  };

  const handleRestartActive = async () => {
    if (!activeTab) return;
    if (activeTab.ptyId) {
      await tauri.ptyKill(activeTab.ptyId).catch(() => {});
      ptyToTabRef.current.delete(activeTab.ptyId);
    }
    xtermRefs.current.get(activeTab.id)?.term.clear();
    setTabs((prev) =>
      prev.map((t) => (t.id === activeTab.id ? { ...t, ptyId: null, exited: false } : t))
    );
  };

  const handleSwitchShell = async (shell: 'powershell' | 'cmd') => {
    if (!activeTab || activeTab.shell === shell) return;
    if (activeTab.ptyId) {
      await tauri.ptyKill(activeTab.ptyId).catch(() => {});
      ptyToTabRef.current.delete(activeTab.ptyId);
    }
    xtermRefs.current.get(activeTab.id)?.term.clear();
    setTabs((prev) =>
      prev.map((t) =>
        t.id === activeTab.id
          ? { ...t, shell, label: shell === 'cmd' ? 'CMD' : 'PowerShell', ptyId: null, exited: false }
          : t
      )
    );
  };

  if (!terminalOpen) return null;

  return (
    <section
      style={{ height: terminalHeight }}
      aria-label="Interactive Terminal Drawer"
      className="flex shrink-0 flex-col border-t border-[var(--border-subtle)] bg-[var(--bg-surface)]"
    >
      {/* Header Bar */}
      <div className="flex h-9 shrink-0 items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--bg-sidebar)] px-3 select-none">
        <div className="flex min-w-0 items-center gap-1.5">
          <TerminalSquare className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
          <div className="flex items-center gap-1 overflow-x-auto">
            {tabs.map((tab, idx) => (
              <div
                key={tab.id}
                className={`flex items-center gap-1 rounded-md px-2 py-0.5 text-[11.5px] font-medium transition ${
                  tab.id === activeTab?.id
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]'
                }`}
              >
                <button type="button" onClick={() => setActiveTabId(tab.id)}>
                  {tab.label} {tabs.length > 1 ? idx + 1 : ''}
                </button>
                <button
                  type="button"
                  onClick={() => handleCloseTab(tab)}
                  aria-label="Close terminal tab"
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
              onClick={() => handleNewTab(activeTab?.shell || 'powershell')}
              title="New terminal tab"
              className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <Plus className="h-3.5 w-3.5" />
            </button>
          )}
        </div>

        <div className="flex items-center gap-1.5">
          {isLocal && activeTab && (
            <>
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
                className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <Eraser className="h-3.5 w-3.5" />
              </button>
              <button
                type="button"
                onClick={() => void handleRestartActive()}
                title="Restart shell"
                className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <RotateCw className="h-3.5 w-3.5" />
              </button>
            </>
          )}
          <button
            type="button"
            onClick={() => setTerminalOpen(false)}
            title="Hide terminal"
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
