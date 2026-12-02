import { useMemo, useState } from 'react';
import {
  Blocks,
  Code2,
  Download,
  FolderOpen,
  FolderPlus,
  Gauge,
  GitBranch,
  Globe,
  Monitor,
  Pencil,
  Plus,
  QrCode,
  Search,
  Server,
  Settings,
  Shield,
  SlidersHorizontal,
  Terminal,
  Trash2,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import {
  PROJECT_FILTER_ALL,
  PROJECT_FILTER_NONE,
  sessionKey,
  useAppStore,
} from '../state/useAppStore';
import type { ManagedServer, SessionSummary } from '../types/models';
import { downloadTextFile, exportSessionAsMarkdown, formatRelativeTime } from '../utils/format';

export function Sidebar() {
  const sidebarWidth = useAppStore((s) => s.sidebarWidth);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const projectsByServer = useAppStore((s) => s.projectsByServer);
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const sessionsByServer = useAppStore((s) => s.sessionsByServer);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessionSearchQuery = useAppStore((s) => s.sessionSearchQuery);
  const chatItemsBySession = useAppStore((s) => s.chatItemsBySession);

  const selectServer = useAppStore((s) => s.selectServer);
  const setProjectFilter = useAppStore((s) => s.setProjectFilter);
  const openLocalFolder = useAppStore((s) => s.openLocalFolder);
  const removeProject = useAppStore((s) => s.removeProject);
  const setSessionSearchQuery = useAppStore((s) => s.setSessionSearchQuery);
  const selectSession = useAppStore((s) => s.selectSession);
  const startNewDraft = useAppStore((s) => s.startNewDraft);
  const renameSessionLocal = useAppStore((s) => s.renameSessionLocal);
  const deleteSession = useAppStore((s) => s.deleteSession);
  const setActiveModal = useAppStore((s) => s.setActiveModal);

  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState('');

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? servers[0] ?? null,
    [servers, activeServerId]
  );

  const projects = projectsByServer[activeServerId] ?? [];
  const allSessions = sessionsByServer[activeServerId] ?? [];

  const filteredSessions = useMemo(() => {
    const q = sessionSearchQuery.trim().toLowerCase();
    const list = allSessions.filter((sess) => {
      if (selectedProjectFilter === PROJECT_FILTER_NONE && sess.project_id) return false;
      if (
        selectedProjectFilter !== PROJECT_FILTER_ALL &&
        selectedProjectFilter !== PROJECT_FILTER_NONE &&
        sess.project_id !== selectedProjectFilter
      ) {
        return false;
      }
      if (!q) return true;
      return (
        sess.title.toLowerCase().includes(q) ||
        sess.session_id.toLowerCase().includes(q) ||
        sess.cwd.toLowerCase().includes(q)
      );
    });

    // Pin waiting_permission & running sessions to top, then sort by recency
    return [...list].sort((a, b) => {
      const rank = (s: SessionSummary) =>
        s.status === 'waiting_permission' ? 0 : s.status === 'running' ? 1 : 2;
      const diff = rank(a) - rank(b);
      if (diff !== 0) return diff;
      return (b.updated_at || '').localeCompare(a.updated_at || '');
    });
  }, [allSessions, selectedProjectFilter, sessionSearchQuery]);

  const proxyBadge = useMemo(() => {
    const p = activeServer?.proxyStatus;
    if (!p) return { label: 'Proxy', tone: 'muted' as const };
    if (p.reload_pending) return { label: 'Pending Reload', tone: 'warn' as const };
    if (p.mode === 'direct' || !p.enabled) return { label: 'Direct', tone: 'muted' as const };
    const host = (p.https_proxy || p.http_proxy || p.all_proxy || 'System')
      .replace(/^https?:\/\//i, '')
      .replace(/\/$/, '');
    return { label: host || 'System Proxy', tone: 'ok' as const };
  }, [activeServer]);

  const handleQuickNewThread = () => {
    startNewDraft();
  };

  const handleExportSession = (sess: SessionSummary, format: 'md' | 'json') => {
    const items = chatItemsBySession[sessionKey(activeServerId, sess.session_id)] ?? [];
    const safeName = (sess.title || sess.session_id).replace(/[^a-zA-Z0-9_-]+/g, '_').slice(0, 40);
    if (format === 'md') {
      downloadTextFile(`${safeName}.md`, exportSessionAsMarkdown(sess, items), 'text/markdown;charset=utf-8');
    } else {
      downloadTextFile(
        `${safeName}.json`,
        JSON.stringify({ session: sess, items }, null, 2),
        'application/json;charset=utf-8'
      );
    }
  };

  return (
    <aside
      style={{ width: sidebarWidth }}
      className="flex h-full shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-sidebar)] select-none"
    >
      {/* 1. Machine / Server Switcher */}
      <div className="border-b border-[var(--border-subtle)] px-2.5 py-2.5">
        <div className="mb-1.5 flex items-center justify-between px-1">
          <span className="text-[10.5px] font-semibold uppercase tracking-[0.06em] text-[var(--ink-faint)]">
            Machines
          </span>
          <div className="flex items-center gap-0.5">
            {activeServer?.isLocal && (
              <button
                type="button"
                onClick={() => setActiveModal('pairing-qr')}
                title="Mobile Pairing QR Code"
                aria-label="Mobile Pairing QR"
                className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <QrCode className="h-3.5 w-3.5" strokeWidth={1.75} />
              </button>
            )}
            <button
              type="button"
              onClick={() => setActiveModal('add-server')}
              title="Add Remote Machine"
              aria-label="Add Remote Server"
              className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <Plus className="h-3.5 w-3.5" strokeWidth={1.85} />
            </button>
          </div>
        </div>

        <div className="space-y-0.5">
          {servers.map((srv) => (
            <ServerRow
              key={srv.id}
              server={srv}
              active={srv.id === activeServerId}
              onClick={() => void selectServer(srv.id)}
            />
          ))}
        </div>
      </div>

      {/* 2. Workspaces / Projects */}
      <div className="border-b border-[var(--border-subtle)] px-2.5 py-2.5">
        <div className="mb-1.5 flex items-center justify-between px-1">
          <span className="text-[10.5px] font-semibold uppercase tracking-[0.06em] text-[var(--ink-faint)]">
            Workspaces
          </span>
          {activeServer?.isLocal && (
            <button
              type="button"
              onClick={() => void openLocalFolder()}
              title="Open Local Folder"
              className="flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[11px] font-medium text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <FolderPlus className="h-3.5 w-3.5" strokeWidth={1.75} />
              <span>Open</span>
            </button>
          )}
        </div>

        <div className="mb-1.5 flex items-center gap-1 px-0.5">
          <button
            type="button"
            onClick={() => setProjectFilter(PROJECT_FILTER_ALL)}
            className={`rounded-md px-2 py-0.5 text-[11.5px] font-medium transition ${
              selectedProjectFilter === PROJECT_FILTER_ALL
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]'
            }`}
          >
            All
          </button>
          <button
            type="button"
            onClick={() => setProjectFilter(PROJECT_FILTER_NONE)}
            title="Projectless / general conversations without a bound workspace"
            className={`rounded-md px-2 py-0.5 text-[11.5px] font-medium transition ${
              selectedProjectFilter === PROJECT_FILTER_NONE
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]'
            }`}
          >
            No Project
          </button>
        </div>

        <div className="max-h-36 space-y-0.5 overflow-y-auto">
          {projects.map((proj) => {
            const selected = selectedProjectFilter === proj.id;
            return (
              <div
                key={proj.id}
                className={`group flex items-center justify-between gap-1 rounded-lg px-2 py-1.5 text-[12.5px] transition ${
                  selected
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                }`}
              >
                <button
                  type="button"
                  onClick={() => setProjectFilter(proj.id)}
                  className="flex min-w-0 flex-1 items-center gap-2 text-left"
                >
                  <FolderOpen
                    className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]"
                    strokeWidth={1.75}
                  />
                  <div className="min-w-0 flex-1">
                    <div className="truncate font-medium leading-tight">{proj.name}</div>
                    {proj.git_branch && (
                      <div className="mt-0.5 flex items-center gap-1.5 text-[10.5px] text-[var(--ink-faint)]">
                        <span className="flex items-center gap-0.5 truncate">
                          <GitBranch className="h-2.5 w-2.5 shrink-0" />
                          {proj.git_branch}
                        </span>
                        {proj.dirty_count > 0 && (
                          <span className="rounded bg-[var(--warn-soft)] px-1 text-[9.5px] font-medium text-[var(--warn)]">
                            {proj.dirty_count}
                          </span>
                        )}
                      </div>
                    )}
                  </div>
                </button>

                <div className="hidden items-center gap-0.5 group-hover:flex">
                  {activeServer?.isLocal && (
                    <>
                      <button
                        type="button"
                        onClick={() => void tauri.openInExplorer(proj.path)}
                        title="Reveal in Explorer"
                        className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-active)] hover:text-[var(--ink-primary)]"
                      >
                        <FolderOpen className="h-3 w-3" />
                      </button>
                      <button
                        type="button"
                        onClick={() => void tauri.openInEditor(proj.path)}
                        title="Open in VS Code"
                        className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-active)] hover:text-[var(--ink-primary)]"
                      >
                        <Code2 className="h-3 w-3" />
                      </button>
                      <button
                        type="button"
                        onClick={() => void tauri.openInTerminal(proj.path)}
                        title="Open External Terminal"
                        className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-active)] hover:text-[var(--ink-primary)]"
                      >
                        <Terminal className="h-3 w-3" />
                      </button>
                    </>
                  )}
                  <button
                    type="button"
                    onClick={() => void removeProject(proj.id)}
                    title="Remove workspace from list"
                    className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                  >
                    <Trash2 className="h-3 w-3" />
                  </button>
                </div>
              </div>
            );
          })}
          {projects.length === 0 && (
            <div className="px-2 py-2 text-[11.5px] text-[var(--ink-faint)]">
              No workspaces added yet.
            </div>
          )}
        </div>
      </div>

      {/* 3. Session Threads */}
      <div className="flex min-h-0 flex-1 flex-col px-2.5 pt-2.5">
        <div className="mb-2 flex items-center justify-between gap-1 px-1">
          <span className="text-[10.5px] font-semibold uppercase tracking-[0.06em] text-[var(--ink-faint)]">
            Threads
          </span>
          <div className="flex items-center gap-1">
            <button
              type="button"
              onClick={handleQuickNewThread}
              className="flex h-6 items-center gap-1 rounded-md bg-[var(--bg-surface)] px-2 text-[11.5px] font-medium text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface-hover)]"
              title="New Thread (Ctrl+N)"
            >
              <Plus className="h-3 w-3" strokeWidth={2} />
              <span>New</span>
            </button>
            <button
              type="button"
              onClick={() => setActiveModal('new-session')}
              title="New Thread with Sandbox / Multi-directory options"
              aria-label="New thread options"
              className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <SlidersHorizontal className="h-3 w-3" strokeWidth={1.75} />
            </button>
          </div>
        </div>

        <div className="relative mb-2">
          <Search className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-[var(--ink-faint)]" />
          <input
            type="text"
            value={sessionSearchQuery}
            onChange={(e) => setSessionSearchQuery(e.target.value)}
            placeholder="Filter threads…"
            className="h-7 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] pl-7 pr-2 text-[12px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:outline-none"
          />
        </div>

        <div className="min-h-0 flex-1 space-y-0.5 overflow-y-auto pb-2">
          {filteredSessions.map((sess) => {
            const isSelected = sess.session_id === activeSessionId;
            const isRenaming = renamingId === sess.session_id;
            return (
              <div
                key={sess.session_id}
                className={`group relative flex items-center gap-2 rounded-lg px-2 py-2 transition ${
                  isSelected
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                }`}
              >
                <span
                  className={`h-1.5 w-1.5 shrink-0 rounded-full ${
                    sess.status === 'waiting_permission'
                      ? 'agy-pulse bg-[var(--warn)]'
                      : sess.status === 'running'
                        ? 'agy-pulse bg-[var(--accent)]'
                        : sess.status === 'error'
                          ? 'bg-[var(--danger)]'
                          : 'bg-[var(--border-strong)]'
                  }`}
                />

                {isRenaming ? (
                  <input
                    autoFocus
                    value={renameDraft}
                    onChange={(e) => setRenameDraft(e.target.value)}
                    onBlur={() => {
                      renameSessionLocal(activeServerId, sess.session_id, renameDraft);
                      setRenamingId(null);
                    }}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') {
                        renameSessionLocal(activeServerId, sess.session_id, renameDraft);
                        setRenamingId(null);
                      } else if (e.key === 'Escape') {
                        setRenamingId(null);
                      }
                    }}
                    className="w-full rounded border border-[var(--border-focus)] bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[12px] text-[var(--ink-primary)] focus:outline-none"
                  />
                ) : (
                  <button
                    type="button"
                    onClick={() => void selectSession(activeServerId, sess.session_id)}
                    className="min-w-0 flex-1 text-left"
                  >
                    <div className="flex items-center gap-1.5">
                      <span className="truncate text-[12.5px] font-medium leading-snug">
                        {sess.title || `Thread ${sess.session_id.slice(0, 8)}`}
                      </span>
                      {sess.pool === 'sandbox' && (
                        <Shield
                          className="h-3 w-3 shrink-0 text-[var(--ok)]"
                          aria-label="Sandbox thread"
                        />
                      )}
                    </div>
                    <div className="mt-0.5 flex items-center gap-1.5 text-[10.5px] text-[var(--ink-faint)]">
                      <span>{formatRelativeTime(sess.updated_at) || 'active'}</span>
                      {!sess.project_id && (
                        <span className="rounded bg-[var(--bg-surface-subtle)] px-1 text-[9.5px] font-medium text-[var(--ink-muted)]">
                          No Project
                        </span>
                      )}
                      {sess.has_swarm && (
                        <span className="rounded bg-[var(--accent-soft)] px-1 text-[9.5px] font-medium text-[var(--accent-ink)]">
                          Swarm
                        </span>
                      )}
                    </div>
                  </button>
                )}

                {!isRenaming && (
                  <div className="hidden shrink-0 items-center gap-0.5 group-hover:flex">
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        setRenamingId(sess.session_id);
                        setRenameDraft(sess.title || '');
                      }}
                      title="Rename thread"
                      className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-active)] hover:text-[var(--ink-primary)]"
                    >
                      <Pencil className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        handleExportSession(sess, e.shiftKey ? 'json' : 'md');
                      }}
                      title="Export Markdown (Shift+Click for JSON)"
                      className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-active)] hover:text-[var(--ink-primary)]"
                    >
                      <Download className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        void deleteSession(activeServerId, sess.session_id);
                      }}
                      title="Delete thread"
                      className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                    >
                      <Trash2 className="h-3 w-3" />
                    </button>
                  </div>
                )}
              </div>
            );
          })}
          {filteredSessions.length === 0 && (
            <div className="px-2 py-6 text-center text-[12px] text-[var(--ink-faint)]">
              No threads match. Start a new thread above.
            </div>
          )}
        </div>
      </div>

      {/* 4. Bottom Utility Strip */}
      <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-sidebar)] p-2">
        {/* Live System Proxy Pill */}
        <button
          type="button"
          onClick={() => setActiveModal('settings')}
          title="Configure System Proxy & Bridge Settings"
          className="mb-1.5 flex w-full items-center justify-between gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[11.5px] transition hover:border-[var(--border-strong)]"
        >
          <span className="flex min-w-0 items-center gap-1.5">
            <span
              className={`h-2 w-2 shrink-0 rounded-full ${
                proxyBadge.tone === 'ok'
                  ? 'bg-[var(--ok)]'
                  : proxyBadge.tone === 'warn'
                    ? 'agy-pulse bg-[var(--warn)]'
                    : 'bg-[var(--ink-faint)]'
              }`}
            />
            <Globe className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.7} />
            <span className="truncate font-mono text-[11px] text-[var(--ink-secondary)]">
              {proxyBadge.label}
            </span>
          </span>
          <span className="shrink-0 text-[10px] font-medium uppercase tracking-wide text-[var(--ink-faint)]">
            {activeServer?.proxyStatus?.mode || 'auto'}
          </span>
        </button>

        <div className="grid grid-cols-3 gap-1">
          <button
            type="button"
            onClick={() => setActiveModal('ecosystem')}
            className="flex items-center justify-center gap-1 rounded-lg px-2 py-1.5 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Blocks className="h-3.5 w-3.5 text-[var(--ink-muted)]" strokeWidth={1.75} />
            <span>MCP</span>
          </button>
          <button
            type="button"
            onClick={() => setActiveModal('quota')}
            className="flex items-center justify-center gap-1 rounded-lg px-2 py-1.5 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Gauge className="h-3.5 w-3.5 text-[var(--ink-muted)]" strokeWidth={1.75} />
            <span>Quota</span>
          </button>
          <button
            type="button"
            onClick={() => setActiveModal('settings')}
            className="flex items-center justify-center gap-1 rounded-lg px-2 py-1.5 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Settings className="h-3.5 w-3.5 text-[var(--ink-muted)]" strokeWidth={1.75} />
            <span>Settings</span>
          </button>
        </div>
      </div>
    </aside>
  );
}

function ServerRow({
  server,
  active,
  onClick,
}: {
  server: ManagedServer;
  active: boolean;
  onClick: () => void;
}) {
  const statusColor =
    server.connectionState === 'connected'
      ? 'bg-[var(--ok)]'
      : server.connectionState === 'connecting' || server.connectionState === 'reconnecting'
        ? 'agy-pulse bg-[var(--warn)]'
        : 'bg-[var(--danger)]';

  return (
    <button
      type="button"
      onClick={onClick}
      className={`flex w-full items-center justify-between gap-2 rounded-lg px-2 py-1.5 text-left transition ${
        active
          ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
      }`}
    >
      <div className="flex min-w-0 items-center gap-2">
        <span className={`h-2 w-2 shrink-0 rounded-full ${statusColor}`} />
        {server.isLocal ? (
          <Monitor className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
        ) : (
          <Server className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
        )}
        <div className="min-w-0 flex-1">
          <div className="truncate text-[12.5px] font-medium">
            {server.isLocal ? 'This PC (Local)' : server.name}
          </div>
          {!server.isLocal && (
            <div className="truncate text-[10px] text-[var(--ink-faint)]">Direct · No Proxy</div>
          )}
        </div>
      </div>
      <div className="flex shrink-0 items-center gap-1 text-[10.5px] text-[var(--ink-faint)]">
        {server.latencyMs !== null && server.connectionState === 'connected' ? (
          <span>{server.latencyMs}ms</span>
        ) : (
          <span className="capitalize">{server.connectionState.replace('_', ' ')}</span>
        )}
      </div>
    </button>
  );
}
