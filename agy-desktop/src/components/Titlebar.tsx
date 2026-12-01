import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Activity,
  ChevronDown,
  Command,
  Copy,
  Minus,
  Monitor,
  Moon,
  PanelRight,
  Server,
  ShieldAlert,
  Square,
  Sun,
  TerminalSquare,
  X,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import { useAppStore } from '../state/useAppStore';
import { BrandMark } from './BrandMark';

export function Titlebar() {
  const servers = useAppStore((s) => s.servers);
  const sessionsByServer = useAppStore((s) => s.sessionsByServer);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const missionControlOpen = useAppStore((s) => s.missionControlOpen);
  const themeMode = useAppStore((s) => s.preferences.theme);
  const resolvedTheme = useAppStore((s) => s.resolvedTheme);

  const setRightPaneOpen = useAppStore((s) => s.setRightPaneOpen);
  const setTerminalOpen = useAppStore((s) => s.setTerminalOpen);
  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const setMissionControlOpen = useAppStore((s) => s.setMissionControlOpen);
  const setTheme = useAppStore((s) => s.setTheme);
  const selectSession = useAppStore((s) => s.selectSession);

  const [maximized, setMaximized] = useState(false);
  const popoverRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    void tauri.isWindowMaximized().then(setMaximized).catch(() => {});
  }, []);

  useEffect(() => {
    if (!missionControlOpen) return;
    const onDocClick = (e: MouseEvent) => {
      if (popoverRef.current && !popoverRef.current.contains(e.target as Node)) {
        setMissionControlOpen(false);
      }
    };
    document.addEventListener('mousedown', onDocClick);
    return () => document.removeEventListener('mousedown', onDocClick);
  }, [missionControlOpen, setMissionControlOpen]);

  const aggregate = useMemo(() => {
    let runningCount = 0;
    const activeItems: {
      serverId: string;
      serverName: string;
      sessionId: string;
      title: string;
      status: string;
    }[] = [];

    for (const srv of servers) {
      const list = sessionsByServer[srv.id] ?? [];
      for (const sess of list) {
        if (sess.status === 'running' || sess.status === 'waiting_permission') {
          runningCount += 1;
          activeItems.push({
            serverId: srv.id,
            serverName: srv.isLocal ? 'This PC' : srv.name,
            sessionId: sess.session_id,
            title: sess.title || `Session ${sess.session_id.slice(0, 8)}`,
            status: sess.status,
          });
        }
      }
    }
    const onlineServers = servers.filter((s) => s.connectionState === 'connected').length;
    return { runningCount, activeItems, onlineServers };
  }, [servers, sessionsByServer]);

  const cycleTheme = () => {
    const next = resolvedTheme === 'dark' ? 'light' : 'dark';
    void setTheme(next);
  };

  return (
    <header
      data-tauri-drag-region
      className="relative z-30 flex h-[42px] shrink-0 select-none items-center justify-between border-b border-[var(--border-subtle)] bg-[var(--bg-sidebar)] px-3"
    >
      {/* Left: Brand mark & wordmark */}
      <div className="flex items-center gap-2.5" data-tauri-drag-region>
        <div className="flex items-center gap-2">
          <div className="flex h-6 w-6 items-center justify-center rounded-md bg-[var(--bg-surface)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]">
            <BrandMark size={16} />
          </div>
          <span className="text-[13px] font-semibold tracking-[-0.01em] text-[var(--ink-primary)]">
            Antigravity
          </span>
        </div>
        <span className="hidden text-[11px] text-[var(--ink-faint)] sm:inline">
          {aggregate.onlineServers}/{Math.max(1, servers.length)} nodes online
        </span>
      </div>

      {/* Center: Global Multi-Server Mission Control Pill + Ctrl+K */}
      <div className="flex items-center gap-2" data-no-drag>
        <div className="relative" ref={popoverRef}>
          <button
            type="button"
            onClick={() => setMissionControlOpen(!missionControlOpen)}
            aria-label="Global Mission Control"
            className={`flex h-7 items-center gap-2 rounded-full border px-2.5 text-[12px] font-medium transition-colors ${
              pendingPermissions.length > 0
                ? 'border-[var(--warn)]/40 bg-[var(--warn-soft)] text-[var(--warn)]'
                : aggregate.runningCount > 0
                  ? 'border-[var(--accent)]/30 bg-[var(--accent-soft)] text-[var(--accent-ink)]'
                  : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
            }`}
          >
            <span
              className={`h-1.5 w-1.5 rounded-full ${
                pendingPermissions.length > 0
                  ? 'agy-pulse bg-[var(--warn)]'
                  : aggregate.runningCount > 0
                    ? 'agy-pulse bg-[var(--accent)]'
                    : 'bg-[var(--ok)]'
              }`}
            />
            <span>
              {aggregate.runningCount > 0 ? `${aggregate.runningCount} running` : 'All idle'}
            </span>
            {pendingPermissions.length > 0 && (
              <>
                <span className="opacity-40">·</span>
                <span className="flex items-center gap-1 font-semibold">
                  <ShieldAlert className="h-3.5 w-3.5" strokeWidth={1.9} />
                  {pendingPermissions.length} approval{pendingPermissions.length > 1 ? 's' : ''}
                </span>
              </>
            )}
            <ChevronDown className="h-3 w-3 opacity-60" />
          </button>

          {missionControlOpen && (
            <div className="absolute left-1/2 top-9 z-50 w-[360px] -translate-x-1/2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 shadow-[var(--shadow-popover)]">
              <div className="mb-2 flex items-center justify-between px-1.5">
                <span className="text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-muted)]">
                  Mission Control · All Machines
                </span>
                <span className="text-[11px] text-[var(--ink-faint)]">
                  {servers.length} machine{servers.length === 1 ? '' : 's'}
                </span>
              </div>

              {pendingPermissions.length > 0 && (
                <div className="mb-2.5">
                  <div className="mb-1 flex items-center gap-1.5 px-1.5 text-[11px] font-medium text-[var(--warn)]">
                    <ShieldAlert className="h-3.5 w-3.5" />
                    Pending Approvals ({pendingPermissions.length})
                  </div>
                  <div className="space-y-1">
                    {pendingPermissions.map((perm) => {
                      const srv = servers.find((s) => s.id === perm.server_id);
                      return (
                        <button
                          key={perm.req_id}
                          type="button"
                          onClick={() => {
                            setMissionControlOpen(false);
                            void selectSession(perm.server_id, perm.session_id);
                          }}
                          className="flex w-full items-start justify-between gap-2 rounded-lg border border-[var(--warn)]/25 bg-[var(--warn-soft)] px-2.5 py-2 text-left transition hover:brightness-95"
                        >
                          <div className="min-w-0">
                            <div className="truncate text-[12px] font-medium text-[var(--ink-primary)]">
                              {perm.title}
                            </div>
                            <div className="truncate font-mono text-[11px] text-[var(--ink-muted)]">
                              {perm.command_or_path || perm.summary}
                            </div>
                          </div>
                          <span className="shrink-0 rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--ink-secondary)]">
                            {srv?.isLocal ? 'This PC' : srv?.name || perm.server_id}
                          </span>
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}

              <div>
                <div className="mb-1 flex items-center gap-1.5 px-1.5 text-[11px] font-medium text-[var(--ink-muted)]">
                  <Activity className="h-3.5 w-3.5" />
                  Active Threads ({aggregate.activeItems.length})
                </div>
                {aggregate.activeItems.length === 0 ? (
                  <div className="rounded-lg bg-[var(--bg-surface-subtle)] px-3 py-3 text-center text-[12px] text-[var(--ink-muted)]">
                    No active runs across connected machines.
                  </div>
                ) : (
                  <div className="max-h-52 space-y-1 overflow-y-auto">
                    {aggregate.activeItems.map((it) => (
                      <button
                        key={`${it.serverId}::${it.sessionId}`}
                        type="button"
                        onClick={() => {
                          setMissionControlOpen(false);
                          void selectSession(it.serverId, it.sessionId);
                        }}
                        className="flex w-full items-center justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left transition hover:bg-[var(--bg-surface-hover)]"
                      >
                        <div className="flex min-w-0 items-center gap-2">
                          <span
                            className={`h-2 w-2 shrink-0 rounded-full ${
                              it.status === 'waiting_permission'
                                ? 'bg-[var(--warn)]'
                                : 'agy-pulse bg-[var(--accent)]'
                            }`}
                          />
                          <span className="truncate text-[12.5px] text-[var(--ink-primary)]">
                            {it.title}
                          </span>
                        </div>
                        <span className="flex shrink-0 items-center gap-1 rounded bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 text-[10.5px] text-[var(--ink-muted)]">
                          {it.serverId === 'local' ? (
                            <Monitor className="h-3 w-3" />
                          ) : (
                            <Server className="h-3 w-3" />
                          )}
                          {it.serverName}
                        </span>
                      </button>
                    ))}
                  </div>
                )}
              </div>
            </div>
          )}
        </div>

        <button
          type="button"
          onClick={() => setActiveModal('command-palette')}
          className="flex h-7 items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 text-[12px] text-[var(--ink-muted)] transition hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)]"
          title="Open Command Palette (Ctrl+K)"
        >
          <Command className="h-3.5 w-3.5" strokeWidth={1.75} />
          <span className="hidden md:inline">Jump or search…</span>
          <kbd className="rounded bg-[var(--bg-surface-subtle)] px-1 py-0.5 text-[10px] font-medium text-[var(--ink-muted)]">
            Ctrl K
          </kbd>
        </button>
      </div>

      {/* Right: Pane toggles, Theme switch, and Custom Window Controls */}
      <div className="flex items-center gap-1" data-no-drag>
        <button
          type="button"
          onClick={cycleTheme}
          title={`Switch theme (current: ${themeMode})`}
          aria-label="Toggle theme"
          className="flex h-7 w-7 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          {resolvedTheme === 'dark' ? (
            <Sun className="h-[15px] w-[15px]" strokeWidth={1.75} />
          ) : (
            <Moon className="h-[15px] w-[15px]" strokeWidth={1.75} />
          )}
        </button>

        <button
          type="button"
          onClick={() => setTerminalOpen(!terminalOpen)}
          title="Toggle Interactive Terminal (Ctrl+`)"
          aria-label="Toggle terminal"
          className={`flex h-7 w-7 items-center justify-center rounded-md transition ${
            terminalOpen
              ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
              : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
          }`}
        >
          <TerminalSquare className="h-[15px] w-[15px]" strokeWidth={1.75} />
        </button>

        <button
          type="button"
          onClick={() => setRightPaneOpen(!rightPaneOpen)}
          title="Toggle Inspector Pane (Diff / Files / Swarm)"
          aria-label="Toggle inspector pane"
          className={`flex h-7 w-7 items-center justify-center rounded-md transition ${
            rightPaneOpen
              ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
              : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
          }`}
        >
          <PanelRight className="h-[15px] w-[15px]" strokeWidth={1.75} />
        </button>

        <div className="mx-1 h-4 w-[1px] bg-[var(--border-subtle)]" />

        <button
          type="button"
          onClick={() => void tauri.minimizeWindow()}
          aria-label="Minimize window"
          className="flex h-7 w-8 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <Minus className="h-3.5 w-3.5" strokeWidth={1.8} />
        </button>
        <button
          type="button"
          onClick={async () => setMaximized(await tauri.toggleMaximizeWindow())}
          aria-label={maximized ? 'Restore window' : 'Maximize window'}
          className="flex h-7 w-8 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          {maximized ? (
            <Copy className="h-3 w-3" strokeWidth={1.8} />
          ) : (
            <Square className="h-3 w-3" strokeWidth={1.8} />
          )}
        </button>
        <button
          type="button"
          onClick={() => void tauri.closeWindow()}
          aria-label="Close window"
          className="flex h-7 w-8 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--danger)] hover:text-white"
        >
          <X className="h-3.5 w-3.5" strokeWidth={1.8} />
        </button>
      </div>
    </header>
  );
}
