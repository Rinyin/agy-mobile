import { useEffect, useMemo, useState } from 'react';
import {
  Blocks,
  FolderOpen,
  FolderPlus,
  Gauge,
  MessageSquare,
  Monitor,
  Moon,
  PanelRight,
  Plus,
  QrCode,
  Search,
  Server,
  Settings,
  Sun,
  TerminalSquare,
} from 'lucide-react';
import { collectChildSessionIds } from '../../state/childSessions';
import { useAppStore } from '../../state/useAppStore';

interface PaletteAction {
  id: string;
  group: string;
  label: string;
  detail?: string;
  icon: typeof Search;
  run: () => void;
}

export function CommandPalette() {
  const servers = useAppStore((s) => s.servers);
  const projectsByServer = useAppStore((s) => s.projectsByServer);
  const sessionsByServer = useAppStore((s) => s.sessionsByServer);
  const activityBySession = useAppStore((s) => s.activityBySession);
  const childSessionRegistry = useAppStore((s) => s.childSessionRegistry);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const terminalOpen = useAppStore((s) => s.terminalOpen);

  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const selectServer = useAppStore((s) => s.selectServer);
  const setProjectFilter = useAppStore((s) => s.setProjectFilter);
  const selectSession = useAppStore((s) => s.selectSession);
  const startNewDraft = useAppStore((s) => s.startNewDraft);
  const openLocalFolder = useAppStore((s) => s.openLocalFolder);
  const setTheme = useAppStore((s) => s.setTheme);
  const setRightPaneOpen = useAppStore((s) => s.setRightPaneOpen);
  const setTerminalOpen = useAppStore((s) => s.setTerminalOpen);

  const [query, setQuery] = useState('');
  const [selectedIndex, setSelectedIndex] = useState(0);

  const actions = useMemo<PaletteAction[]>(() => {
    const out: PaletteAction[] = [
      {
        id: 'act_new_thread',
        group: 'Actions',
        label: 'New Thread',
        detail: 'Start a fresh conversation',
        icon: Plus,
        run: () => {
          setActiveModal(null);
          startNewDraft();
        },
      },
      {
        id: 'act_open_folder',
        group: 'Actions',
        label: 'Open Local Folder',
        detail: 'Add a workspace directory on This PC',
        icon: FolderPlus,
        run: () => {
          setActiveModal(null);
          void openLocalFolder();
        },
      },
      {
        id: 'act_theme_light',
        group: 'Appearance',
        label: 'Switch to Soft Light Theme',
        icon: Sun,
        run: () => {
          void setTheme('light');
          setActiveModal(null);
        },
      },
      {
        id: 'act_theme_dark',
        group: 'Appearance',
        label: 'Switch to Warm Dark Theme',
        icon: Moon,
        run: () => {
          void setTheme('dark');
          setActiveModal(null);
        },
      },
      {
        id: 'act_toggle_terminal',
        group: 'View',
        label: terminalOpen ? 'Hide Interactive Terminal' : 'Open Interactive Terminal',
        detail: 'Ctrl+`',
        icon: TerminalSquare,
        run: () => {
          setTerminalOpen(!terminalOpen);
          setActiveModal(null);
        },
      },
      {
        id: 'act_toggle_inspector',
        group: 'View',
        label: rightPaneOpen ? 'Hide Right Inspector Pane' : 'Open Right Inspector Pane',
        detail: 'Diff · Files · Swarm',
        icon: PanelRight,
        run: () => {
          setRightPaneOpen(!rightPaneOpen);
          setActiveModal(null);
        },
      },
      {
        id: 'act_ecosystem',
        group: 'Panels',
        label: 'Open Ecosystem (MCP / Plugins / Agents)',
        icon: Blocks,
        run: () => setActiveModal('ecosystem'),
      },
      {
        id: 'act_quota',
        group: 'Panels',
        label: 'Open Quota & AI Credits',
        icon: Gauge,
        run: () => setActiveModal('quota'),
      },
      {
        id: 'act_pairing_qr',
        group: 'Panels',
        label: 'Show Mobile Pairing QR Code',
        icon: QrCode,
        run: () => setActiveModal('pairing-qr'),
      },
      {
        id: 'act_settings',
        group: 'Panels',
        label: 'Open Settings & Proxy Configuration',
        icon: Settings,
        run: () => setActiveModal('settings'),
      },
    ];

    for (const srv of servers) {
      out.push({
        id: `srv_${srv.id}`,
        group: 'Machines',
        label: srv.isLocal ? 'Switch to This PC (Local)' : `Switch to ${srv.name}`,
        detail: srv.remoteUrl,
        icon: srv.isLocal ? Monitor : Server,
        run: () => {
          setActiveModal(null);
          void selectServer(srv.id);
        },
      });
    }

    for (const proj of projectsByServer[activeServerId] ?? []) {
      out.push({
        id: `proj_${proj.id}`,
        group: 'Workspaces',
        label: proj.name,
        detail: proj.path,
        icon: FolderOpen,
        run: () => {
          setProjectFilter(proj.id);
          setActiveModal(null);
        },
      });
    }

    for (const srv of servers) {
      const list = sessionsByServer[srv.id] ?? [];
      const childIds = collectChildSessionIds(srv.id, list, activityBySession, childSessionRegistry);
      for (const sess of list) {
        if (childIds.has(sess.session_id)) continue;
        out.push({
          id: `sess_${srv.id}_${sess.session_id}`,
          group: 'Threads',
          label: sess.title || `Thread ${sess.session_id.slice(0, 8)}`,
          detail: `${srv.isLocal ? 'This PC' : srv.name} · ${sess.status}`,
          icon: MessageSquare,
          run: () => {
            setActiveModal(null);
            void selectSession(srv.id, sess.session_id);
          },
        });
      }
    }

    return out;
  }, [
    servers,
    projectsByServer,
    sessionsByServer,
    activityBySession,
    childSessionRegistry,
    activeServerId,
    rightPaneOpen,
    terminalOpen,
    setActiveModal,
    startNewDraft,
    openLocalFolder,
    setTheme,
    setTerminalOpen,
    setRightPaneOpen,
    selectServer,
    setProjectFilter,
    selectSession,
  ]);

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    if (!q) return actions.slice(0, 18);
    return actions
      .filter(
        (a) =>
          a.label.toLowerCase().includes(q) ||
          a.group.toLowerCase().includes(q) ||
          (a.detail?.toLowerCase().includes(q) ?? false)
      )
      .slice(0, 18);
  }, [actions, query]);

  useEffect(() => {
    setSelectedIndex(0);
  }, [query]);

  return (
    <div
      className="fixed inset-0 z-50 flex items-start justify-center bg-[var(--bg-overlay)] pt-[11vh] px-4 backdrop-blur-[2px]"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) setActiveModal(null);
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-label="Command Palette"
        className="w-full max-w-xl overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)]"
      >
        <div className="flex items-center gap-2.5 border-b border-[var(--border-subtle)] px-4 py-3">
          <Search className="h-4 w-4 text-[var(--ink-faint)]" />
          <input
            autoFocus
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'ArrowDown') {
                e.preventDefault();
                setSelectedIndex((i) => (filtered.length ? (i + 1) % filtered.length : 0));
              } else if (e.key === 'ArrowUp') {
                e.preventDefault();
                setSelectedIndex((i) =>
                  filtered.length ? (i - 1 + filtered.length) % filtered.length : 0
                );
              } else if (e.key === 'Enter' && filtered[selectedIndex]) {
                e.preventDefault();
                filtered[selectedIndex].run();
              } else if (e.key === 'Escape') {
                e.preventDefault();
                setActiveModal(null);
              }
            }}
            placeholder="Jump to thread, machine, workspace, or action…"
            className="flex-1 bg-transparent text-[13.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none"
          />
          <kbd className="rounded bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-faint)]">
            ESC
          </kbd>
        </div>

        <div className="max-h-80 overflow-y-auto p-1.5">
          {filtered.map((item, idx) => {
            const Icon = item.icon;
            return (
              <button
                key={item.id}
                type="button"
                onClick={item.run}
                onMouseEnter={() => setSelectedIndex(idx)}
                className={`flex w-full items-center justify-between gap-3 rounded-xl px-3 py-2 text-left text-[12.5px] transition ${
                  idx === selectedIndex
                    ? 'bg-[var(--bg-surface-hover)] text-[var(--ink-primary)]'
                    : 'text-[var(--ink-secondary)]'
                }`}
              >
                <div className="flex min-w-0 items-center gap-2.5">
                  <Icon className="h-4 w-4 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
                  <div className="min-w-0">
                    <div className="truncate font-medium">{item.label}</div>
                    {item.detail && (
                      <div className="truncate text-[11px] text-[var(--ink-faint)]">
                        {item.detail}
                      </div>
                    )}
                  </div>
                </div>
                <span className="shrink-0 rounded bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--ink-faint)]">
                  {item.group}
                </span>
              </button>
            );
          })}
          {filtered.length === 0 && (
            <div className="py-8 text-center text-[12.5px] text-[var(--ink-faint)]">
              No matching commands or threads.
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
