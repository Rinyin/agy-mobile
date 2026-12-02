import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Bell,
  Blocks,
  Check,
  ChevronDown,
  Code2,
  Download,
  Folder,
  FolderOpen,
  FolderPlus,
  Gauge,
  GitBranch,
  Globe,
  Home,
  MessageSquare,
  Monitor,
  Pencil,
  Plus,
  QrCode,
  Search,
  Server,
  Settings,
  Shield,
  SlidersHorizontal,
  SquarePen,
  Terminal,
  Trash2,
  X,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import {
  PROJECT_FILTER_NONE,
  sessionKey,
  useAppStore,
} from '../state/useAppStore';
import type { ManagedServer, SessionSummary } from '../types/models';
import { downloadTextFile, exportSessionAsMarkdown } from '../utils/format';

const MAX_COLLAPSED_THREADS = 5;

export function Sidebar() {
  const sidebarWidth = useAppStore((s) => s.sidebarWidth);
  const sidebarCollapsed = useAppStore((s) => s.sidebarCollapsed);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const projectsByServer = useAppStore((s) => s.projectsByServer);
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const sessionsByServer = useAppStore((s) => s.sessionsByServer);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessionSearchQuery = useAppStore((s) => s.sessionSearchQuery);
  const chatItemsBySession = useAppStore((s) => s.chatItemsBySession);
  const parkedBySession = useAppStore((s) => s.parkedBySession);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);
  const draftProjectId = useAppStore((s) => s.draftProjectId);

  const setSidebarCollapsed = useAppStore((s) => s.setSidebarCollapsed);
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
  const setMissionControlOpen = useAppStore((s) => s.setMissionControlOpen);

  const [machineMenuOpen, setMachineMenuOpen] = useState(false);
  const [searchOpen, setSearchOpen] = useState(false);
  const [expandedGroups, setExpandedGroups] = useState<Record<string, boolean>>({});
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState('');

  const machineRef = useRef<HTMLDivElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!machineMenuOpen) return;
    const onDown = (e: MouseEvent) => {
      if (machineRef.current && !machineRef.current.contains(e.target as Node)) {
        setMachineMenuOpen(false);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setMachineMenuOpen(false);
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [machineMenuOpen]);

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? servers[0] ?? null,
    [servers, activeServerId]
  );

  const projects = projectsByServer[activeServerId] ?? [];
  const allSessions = sessionsByServer[activeServerId] ?? [];

  const activeSession = useMemo(
    () => allSessions.find((s) => s.session_id === activeSessionId) ?? null,
    [allSessions, activeSessionId]
  );

  const searchQuery = sessionSearchQuery.trim().toLowerCase();

  const matchesSearch = (sess: SessionSummary) => {
    if (!searchQuery) return true;
    return (
      sess.title.toLowerCase().includes(searchQuery) ||
      sess.session_id.toLowerCase().includes(searchQuery) ||
      sess.cwd.toLowerCase().includes(searchQuery) ||
      (sess.branch_label ?? '').toLowerCase().includes(searchQuery)
    );
  };

  // Group sessions by project_id + a dedicated No Project group, keeping forked child branches indented beneath parents
  const { sessionsByProject, projectlessSessions } = useMemo(() => {
    const projectIds = new Set(projects.map((p) => p.id));
    const byProject: Record<string, SessionSummary[]> = {};
    const projectless: SessionSummary[] = [];

    for (const p of projects) {
      byProject[p.id] = [];
    }

    const sortSessions = (list: SessionSummary[]) => {
      const sorted = [...list].sort((a, b) =>
        (b.updated_at || b.created_at || '').localeCompare(a.updated_at || a.created_at || '')
      );
      // Order forked children directly beneath their parent when both exist in this group
      const byId = new Map(sorted.map((s) => [s.session_id, s]));
      const childrenByParent = new Map<string, SessionSummary[]>();
      const roots: SessionSummary[] = [];
      for (const s of sorted) {
        if (s.parent_session_id && byId.has(s.parent_session_id)) {
          const arr = childrenByParent.get(s.parent_session_id) ?? [];
          arr.push(s);
          childrenByParent.set(s.parent_session_id, arr);
        } else {
          roots.push(s);
        }
      }
      const ordered: SessionSummary[] = [];
      const visited = new Set<string>();
      const visit = (s: SessionSummary) => {
        if (visited.has(s.session_id)) return;
        visited.add(s.session_id);
        ordered.push(s);
        const kids = childrenByParent.get(s.session_id);
        if (kids) {
          for (const k of kids) visit(k);
        }
      };
      for (const r of roots) visit(r);
      for (const s of sorted) visit(s);
      return ordered;
    };

    for (const sess of allSessions) {
      if (!matchesSearch(sess)) continue;
      if (sess.project_id && projectIds.has(sess.project_id)) {
        byProject[sess.project_id].push(sess);
      } else {
        projectless.push(sess);
      }
    }

    for (const pid of Object.keys(byProject)) {
      byProject[pid] = sortSessions(byProject[pid]);
    }
    return {
      sessionsByProject: byProject,
      projectlessSessions: sortSessions(projectless),
    };
  }, [projects, allSessions, searchQuery]);

  const proxyBadge = useMemo(() => {
    const p = activeServer?.proxyStatus;
    if (!p) return { label: '代理', tone: 'muted' as const };
    if (p.reload_pending) return { label: '待重载', tone: 'warn' as const };
    if (p.mode === 'direct' || !p.enabled) return { label: '直连', tone: 'muted' as const };
    const host = (p.https_proxy || p.http_proxy || p.all_proxy || '系统代理')
      .replace(/^https?:\/\//i, '')
      .replace(/\/$/, '');
    return { label: host || '系统代理', tone: 'ok' as const };
  }, [activeServer]);

  const activeRunningOrPending = useMemo(() => {
    let count = pendingPermissions.length;
    for (const list of Object.values(sessionsByServer)) {
      for (const s of list) {
        const key = `${activeServerId}::${s.session_id}`;
        if (!s.parked_waiting_subagents && !parkedBySession[key] && (s.status === 'running' || s.status === 'waiting_permission')) {
          count += 1;
        }
      }
    }
    return count;
  }, [pendingPermissions, sessionsByServer, activeServerId, parkedBySession]);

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

  const toggleGroupExpanded = (groupId: string) => {
    setExpandedGroups((prev) => ({ ...prev, [groupId]: !prev[groupId] }));
  };

  const renderThreadRow = (sess: SessionSummary, isBranchChild: boolean) => {
    const isSelected = sess.session_id === activeSessionId;
    const isRenaming = renamingId === sess.session_id;
    const sk = sessionKey(activeServerId, sess.session_id);
    const isParked = Boolean(sess.parked_waiting_subagents || parkedBySession[sk]);
    const showLiveDot =
      !isParked &&
      (sess.status === 'running' || sess.status === 'waiting_permission' || sess.status === 'error');

    return (
      <div
        key={sess.session_id}
        className={`group relative flex h-[30px] items-center gap-1.5 rounded-[9px] pr-2 transition ${
          isBranchChild ? 'pl-[40px]' : 'pl-[28px]'
        } ${
          isSelected
            ? 'bg-[var(--bg-surface-active)] font-medium text-[var(--ink-primary)]'
            : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
        }`}
      >
        {showLiveDot && (
          <span
            aria-label={sess.status}
            className={`h-1.5 w-1.5 shrink-0 rounded-full ${
              sess.status === 'waiting_permission'
                ? 'agy-pulse bg-[var(--warn)]'
                : sess.status === 'running'
                  ? 'agy-pulse bg-[var(--accent)]'
                  : 'bg-[var(--danger)]'
            }`}
          />
        )}
        {(isBranchChild || sess.parent_session_id) && (
          <GitBranch
            className="h-3 w-3 shrink-0 text-[var(--ink-faint)]"
            strokeWidth={1.7}
            aria-label="Branched thread"
          />
        )}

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
            className="w-full rounded-md border border-[var(--border-focus)] bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[12.5px] text-[var(--ink-primary)] focus:outline-none"
          />
        ) : (
          <button
            type="button"
            onClick={() => void selectSession(activeServerId, sess.session_id)}
            title={sess.title || `Thread ${sess.session_id.slice(0, 8)}`}
            className="flex min-w-0 flex-1 items-center gap-1.5 text-left"
          >
            <span className="codex-fade-mask block min-w-0 flex-1 overflow-hidden whitespace-nowrap text-[13px] leading-none">
              {sess.title || `对话 ${sess.session_id.slice(0, 8)}`}
            </span>
            {sess.pool === 'sandbox' && (
              <Shield
                className="h-3 w-3 shrink-0 text-[var(--ok)]"
                aria-label="Sandbox thread"
              />
            )}
          </button>
        )}

        {!isRenaming && (
          <div className="hidden shrink-0 items-center gap-0.5 bg-inherit pl-1 group-hover:flex">
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                setRenamingId(sess.session_id);
                setRenameDraft(sess.title || '');
              }}
              title="重命名"
              className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
            >
              <Pencil className="h-3 w-3" />
            </button>
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                handleExportSession(sess, e.shiftKey ? 'json' : 'md');
              }}
              title="导出 Markdown (Shift+点击导出 JSON)"
              className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
            >
              <Download className="h-3 w-3" />
            </button>
            <button
              type="button"
              onClick={(e) => {
                e.stopPropagation();
                void deleteSession(activeServerId, sess.session_id);
              }}
              title="删除对话"
              className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
            >
              <Trash2 className="h-3 w-3" />
            </button>
          </div>
        )}
      </div>
    );
  };

  return (
    <div className="flex h-full shrink-0 select-none bg-[var(--bg-shell)]">
      {/* Slim 44px Codex-Style Left Icon Rail */}
      <nav
        aria-label="Primary rail"
        className="flex w-[44px] shrink-0 flex-col items-center justify-between border-r border-[var(--border-subtle)] py-2"
      >
        <div className="flex flex-col items-center gap-1.5">
          <button
            type="button"
            onClick={() => setSidebarCollapsed(!sidebarCollapsed)}
            title="工作区与对话"
            aria-label="Threads navigation"
            className={`flex h-8 w-8 items-center justify-center rounded-xl transition ${
              !sidebarCollapsed
                ? 'bg-[var(--ink-primary)] text-[var(--bg-canvas)] shadow-xs'
                : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
            }`}
          >
            <Home className="h-[16px] w-[16px]" strokeWidth={1.8} />
          </button>

          <button
            type="button"
            onClick={() => setActiveModal('ecosystem')}
            title="MCP 与生态扩展"
            aria-label="Open MCP and ecosystem"
            className="flex h-8 w-8 items-center justify-center rounded-xl text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Blocks className="h-[16px] w-[16px]" strokeWidth={1.65} />
          </button>

          <button
            type="button"
            onClick={() => setActiveModal('quota')}
            title="配额与用量"
            aria-label="Open Quota"
            className="flex h-8 w-8 items-center justify-center rounded-xl text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Gauge className="h-[16px] w-[16px]" strokeWidth={1.65} />
          </button>

          {activeServer?.isLocal && (
            <button
              type="button"
              onClick={() => setActiveModal('pairing-qr')}
              title="手机端扫码配对"
              aria-label="Mobile Pairing QR"
              className="flex h-8 w-8 items-center justify-center rounded-xl text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <QrCode className="h-[16px] w-[16px]" strokeWidth={1.65} />
            </button>
          )}
        </div>

        <div className="flex flex-col items-center gap-1.5">
          <button
            type="button"
            onClick={() => setActiveModal('settings')}
            title={`代理：${proxyBadge.label}`}
            aria-label="Proxy status"
            className="relative flex h-8 w-8 items-center justify-center rounded-xl text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Globe className="h-[16px] w-[16px]" strokeWidth={1.65} />
            <span
              className={`absolute right-1.5 top-1.5 h-1.5 w-1.5 rounded-full ${
                proxyBadge.tone === 'ok'
                  ? 'bg-[var(--ok)]'
                  : proxyBadge.tone === 'warn'
                    ? 'agy-pulse bg-[var(--warn)]'
                    : 'bg-[var(--ink-faint)]'
              }`}
            />
          </button>

          <button
            type="button"
            onClick={() => setActiveModal('settings')}
            title="设置"
            aria-label="Open Settings"
            className="flex h-8 w-8 items-center justify-center rounded-xl text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Settings className="h-[16px] w-[16px]" strokeWidth={1.65} />
          </button>
        </div>
      </nav>

      {/* Collapsible Unified Project-Grouped Sidebar Column */}
      {!sidebarCollapsed && (
        <aside
          style={{ width: sidebarWidth }}
          className="flex h-full shrink-0 flex-col bg-[var(--bg-shell)]"
        >
          {/* Top Header: Machine Switcher Dropdown + Activity Bell + Search */}
          <div className="flex items-center justify-between gap-1 px-3 pt-2 pb-1.5">
            <div className="relative min-w-0" ref={machineRef}>
              <button
                type="button"
                data-testid="machine-switcher-trigger"
                aria-label="Switch machine"
                aria-expanded={machineMenuOpen}
                onClick={() => setMachineMenuOpen((v) => !v)}
                className="flex max-w-[180px] items-center gap-1.5 rounded-xl px-1.5 py-1 text-left text-[14.5px] font-semibold tracking-[-0.015em] text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
              >
                <span
                  className={`h-2 w-2 shrink-0 rounded-full ${
                    activeServer?.connectionState === 'connected'
                      ? 'bg-[var(--ok)]'
                      : activeServer?.connectionState === 'connecting' ||
                          activeServer?.connectionState === 'reconnecting'
                        ? 'agy-pulse bg-[var(--warn)]'
                        : 'bg-[var(--danger)]'
                  }`}
                />
                <span className="truncate">
                  {activeServer?.isLocal ? '此计算机' : activeServer?.name || '此计算机'}
                </span>
                <ChevronDown className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
              </button>

              {machineMenuOpen && (
                <div
                  data-testid="machine-switcher-popover"
                  className="absolute left-0 top-full z-50 mt-1.5 w-[264px] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)]"
                >
                  <div className="px-2.5 py-1 text-[11px] font-medium text-[var(--ink-faint)]">
                    切换计算设备
                  </div>
                  <div className="space-y-0.5">
                    {servers.map((srv) => (
                      <MachineMenuRow
                        key={srv.id}
                        server={srv}
                        active={srv.id === activeServerId}
                        onClick={() => {
                          setMachineMenuOpen(false);
                          void selectServer(srv.id);
                        }}
                      />
                    ))}
                  </div>

                  <div className="my-1.5 border-t border-[var(--border-subtle)]" />

                  <button
                    type="button"
                    onClick={() => {
                      setMachineMenuOpen(false);
                      setActiveModal('add-server');
                    }}
                    className="flex w-full items-center gap-2 rounded-xl px-2.5 py-1.5 text-[12.5px] text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                  >
                    <Plus className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
                    <span>添加远程服务器…</span>
                  </button>

                  {activeServer?.isLocal && (
                    <button
                      type="button"
                      onClick={() => {
                        setMachineMenuOpen(false);
                        setActiveModal('pairing-qr');
                      }}
                      className="flex w-full items-center gap-2 rounded-xl px-2.5 py-1.5 text-[12.5px] text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                    >
                      <QrCode className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
                      <span>手机配对二维码</span>
                    </button>
                  )}
                </div>
              )}
            </div>

            <div className="flex shrink-0 items-center gap-0.5">
              <button
                type="button"
                onClick={() => setMissionControlOpen(true)}
                title="活动与任务总览"
                aria-label="Open activity overview"
                className="relative flex h-7 w-7 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <Bell className="h-[15px] w-[15px]" strokeWidth={1.65} />
                {activeRunningOrPending > 0 && (
                  <span className="absolute right-1.5 top-1.5 h-1.5 w-1.5 rounded-full bg-[var(--accent)]" />
                )}
              </button>
              <button
                type="button"
                onClick={() => {
                  setSearchOpen((v) => {
                    const next = !v;
                    if (next) requestAnimationFrame(() => searchInputRef.current?.focus());
                    else setSessionSearchQuery('');
                    return next;
                  });
                }}
                title="筛选对话"
                aria-label="Search threads"
                className={`flex h-7 w-7 items-center justify-center rounded-lg transition ${
                  searchOpen || searchQuery
                    ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                    : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                }`}
              >
                <Search className="h-[15px] w-[15px]" strokeWidth={1.65} />
              </button>
            </div>
          </div>

          {/* Quiet New Chat Row (Codex style) */}
          <div className="mx-2 mb-2.5 flex items-center gap-1">
            <button
              type="button"
              onClick={() => startNewDraft()}
              aria-label="New"
              title="新聊天 (Ctrl+N)"
              className="flex h-8 flex-1 items-center gap-2 rounded-[10px] px-2.5 text-[13.5px] font-normal text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
            >
              <SquarePen className="h-[15px] w-[15px] text-[var(--ink-secondary)]" strokeWidth={1.65} />
              <span>新聊天</span>
            </button>
            <button
              type="button"
              onClick={() => setActiveModal('new-session')}
              title="新建高级选项（Sandbox / 附加目录）"
              aria-label="New thread options"
              className="flex h-8 w-8 shrink-0 items-center justify-center rounded-[10px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <SlidersHorizontal className="h-3.5 w-3.5" strokeWidth={1.65} />
            </button>
          </div>

          {/* Optional Inline Search Input */}
          {(searchOpen || searchQuery.length > 0) && (
            <div className="mx-2.5 mb-2.5">
              <div className="relative flex items-center">
                <Search className="pointer-events-none absolute left-2.5 h-3.5 w-3.5 text-[var(--ink-faint)]" />
                <input
                  ref={searchInputRef}
                  type="text"
                  value={sessionSearchQuery}
                  onChange={(e) => setSessionSearchQuery(e.target.value)}
                  placeholder="搜索对话或路径…"
                  className="h-8 w-full rounded-xl bg-[var(--bg-surface)] pl-8 pr-7 text-[12.5px] text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)] placeholder:text-[var(--ink-faint)] focus:ring-[var(--border-focus)] focus:outline-none"
                />
                {sessionSearchQuery && (
                  <button
                    type="button"
                    onClick={() => setSessionSearchQuery('')}
                    aria-label="Clear search"
                    className="absolute right-2 rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
                  >
                    <X className="h-3 w-3" />
                  </button>
                )}
              </div>
            </div>
          )}

          {/* Unified Project-Grouped Thread Tree */}
          <div className="min-h-0 flex-1 overflow-y-auto px-2 pb-2">
            <div className="mb-1.5 flex items-center justify-between px-2">
              <span className="text-[11.5px] font-medium text-[var(--ink-faint)]">项目</span>
              {activeServer?.isLocal && (
                <button
                  type="button"
                  onClick={() => void openLocalFolder()}
                  title="打开本地文件夹"
                  className="flex items-center gap-1 rounded-lg px-1.5 py-0.5 text-[11.5px] text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                >
                  <FolderPlus className="h-3.5 w-3.5" strokeWidth={1.65} />
                  <span>打开文件夹</span>
                </button>
              )}
            </div>

            <div className="space-y-3">
              {projects.map((proj) => {
                const projThreads = sessionsByProject[proj.id] ?? [];
                const isProjectSelected =
                  activeSession?.project_id === proj.id ||
                  (!activeSession && draftProjectId === proj.id) ||
                  selectedProjectFilter === proj.id;
                const isExpanded = Boolean(expandedGroups[proj.id] || searchQuery);
                const visibleThreads = isExpanded
                  ? projThreads
                  : projThreads.slice(0, MAX_COLLAPSED_THREADS);
                const hiddenCount = projThreads.length - visibleThreads.length;
                const visibleIds = new Set(visibleThreads.map((t) => t.session_id));

                return (
                  <div key={proj.id} data-testid={`project-group-${proj.id}`}>
                    {/* Folder Header Row */}
                    <div
                      className={`group flex h-[34px] items-center justify-between gap-1 rounded-[10px] px-2.5 transition ${
                        isProjectSelected
                          ? 'bg-[var(--bg-surface-active)] font-medium text-[var(--ink-primary)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                      }`}
                    >
                      <button
                        type="button"
                        onClick={() => {
                          setProjectFilter(proj.id);
                          if (!activeSessionId) {
                            startNewDraft({ projectId: proj.id, focusComposer: false });
                          }
                        }}
                        title={proj.path}
                        className="flex min-w-0 flex-1 items-center gap-2 text-left"
                      >
                        <Folder
                          className="h-[15px] w-[15px] shrink-0 text-[var(--ink-muted)]"
                          strokeWidth={1.6}
                        />
                        <span className="truncate text-[13.5px] leading-none">{proj.name}</span>
                        {proj.dirty_count > 0 && (
                          <span
                            title={`${proj.dirty_count} 个未提交变更`}
                            className="h-1.5 w-1.5 shrink-0 rounded-full bg-[var(--warn)]"
                          />
                        )}
                      </button>

                      {/* Hover Quick Actions */}
                      <div className="hidden shrink-0 items-center gap-0.5 group-hover:flex">
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            startNewDraft({ projectId: proj.id });
                          }}
                          title={`在 ${proj.name} 中新聊天`}
                          aria-label={`New chat in ${proj.name}`}
                          className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                        >
                          <Plus className="h-3.5 w-3.5" />
                        </button>
                        {activeServer?.isLocal && (
                          <>
                            <button
                              type="button"
                              onClick={(e) => {
                                e.stopPropagation();
                                void tauri.openInExplorer(proj.path);
                              }}
                              title="在资源管理器中显示"
                              className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                            >
                              <FolderOpen className="h-3 w-3" />
                            </button>
                            <button
                              type="button"
                              onClick={(e) => {
                                e.stopPropagation();
                                void tauri.openInEditor(proj.path);
                              }}
                              title="在 VS Code 中打开"
                              className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                            >
                              <Code2 className="h-3 w-3" />
                            </button>
                            <button
                              type="button"
                              onClick={(e) => {
                                e.stopPropagation();
                                void tauri.openInTerminal(proj.path);
                              }}
                              title="在外部终端打开"
                              className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                            >
                              <Terminal className="h-3 w-3" />
                            </button>
                          </>
                        )}
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            void removeProject(proj.id);
                          }}
                          title="从列表移除项目"
                          className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                        >
                          <Trash2 className="h-3 w-3" />
                        </button>
                      </div>
                    </div>

                    {/* Indented Threads under Project */}
                    {visibleThreads.length > 0 && (
                      <div className="mt-0.5 space-y-0.5">
                        {visibleThreads.map((sess) => {
                          const isBranchChild = Boolean(
                            sess.parent_session_id && visibleIds.has(sess.parent_session_id)
                          );
                          return renderThreadRow(sess, isBranchChild);
                        })}
                        {hiddenCount > 0 && (
                          <button
                            type="button"
                            onClick={() => toggleGroupExpanded(proj.id)}
                            className="flex h-7 w-full items-center pl-[28px] text-left text-[12px] text-[var(--ink-faint)] transition hover:text-[var(--ink-primary)]"
                          >
                            展开显示 ({hiddenCount})
                          </button>
                        )}
                        {isExpanded && !searchQuery && projThreads.length > MAX_COLLAPSED_THREADS && (
                          <button
                            type="button"
                            onClick={() => toggleGroupExpanded(proj.id)}
                            className="flex h-7 w-full items-center pl-[28px] text-left text-[12px] text-[var(--ink-faint)] transition hover:text-[var(--ink-primary)]"
                          >
                            收起
                          </button>
                        )}
                      </div>
                    )}
                  </div>
                );
              })}

              {/* Dedicated No Project Group */}
              <div data-testid="project-group-none">
                <div
                  className={`group flex h-[34px] items-center justify-between gap-1 rounded-[10px] px-2.5 transition ${
                    (!activeSession && draftProjectId === PROJECT_FILTER_NONE) ||
                    (activeSession && !activeSession.project_id) ||
                    selectedProjectFilter === PROJECT_FILTER_NONE
                      ? 'bg-[var(--bg-surface-active)] font-medium text-[var(--ink-primary)]'
                      : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                  }`}
                >
                  <button
                    type="button"
                    aria-label="No Project"
                    onClick={() => {
                      setProjectFilter(PROJECT_FILTER_NONE);
                      if (!activeSessionId) {
                        startNewDraft({ projectId: PROJECT_FILTER_NONE, focusComposer: false });
                      }
                    }}
                    className="flex min-w-0 flex-1 items-center gap-2 text-left"
                  >
                    <MessageSquare
                      className="h-[15px] w-[15px] shrink-0 text-[var(--ink-muted)]"
                      strokeWidth={1.6}
                    />
                    <span className="truncate text-[13.5px] leading-none">无项目 · No Project</span>
                  </button>
                  <div className="hidden shrink-0 items-center group-hover:flex">
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        startNewDraft({ projectId: PROJECT_FILTER_NONE });
                      }}
                      title="新建无项目对话"
                      className="rounded-md p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                    >
                      <Plus className="h-3.5 w-3.5" />
                    </button>
                  </div>
                </div>

                {projectlessSessions.length > 0 && (
                  <div className="mt-0.5 space-y-0.5">
                    {(expandedGroups.__none__ || searchQuery
                      ? projectlessSessions
                      : projectlessSessions.slice(0, MAX_COLLAPSED_THREADS)
                    ).map((sess, _idx, arr) => {
                      const ids = new Set(arr.map((x) => x.session_id));
                      return renderThreadRow(
                        sess,
                        Boolean(sess.parent_session_id && ids.has(sess.parent_session_id))
                      );
                    })}
                    {!expandedGroups.__none__ &&
                      !searchQuery &&
                      projectlessSessions.length > MAX_COLLAPSED_THREADS && (
                        <button
                          type="button"
                          onClick={() => toggleGroupExpanded('__none__')}
                          className="flex h-7 w-full items-center pl-[28px] text-left text-[12px] text-[var(--ink-faint)] transition hover:text-[var(--ink-primary)]"
                        >
                          展开显示 ({projectlessSessions.length - MAX_COLLAPSED_THREADS})
                        </button>
                      )}
                  </div>
                )}
              </div>

              {projects.length === 0 && projectlessSessions.length === 0 && (
                <div className="px-3 py-6 text-center text-[12px] text-[var(--ink-faint)]">
                  {searchQuery ? '没有匹配的对话' : '点击上方「打开文件夹」或直接输入开始对话'}
                </div>
              )}
            </div>
          </div>

          {/* Quiet Bottom Utility Strip (Zero harsh borders) */}
          <div className="px-2.5 pb-2 pt-1.5">
            <button
              type="button"
              onClick={() => setActiveModal('settings')}
              title="配置代理与连接"
              className="flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-1.5 text-[11.5px] text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <span className="flex min-w-0 items-center gap-1.5">
                <span
                  className={`h-1.5 w-1.5 shrink-0 rounded-full ${
                    proxyBadge.tone === 'ok'
                      ? 'bg-[var(--ok)]'
                      : proxyBadge.tone === 'warn'
                        ? 'agy-pulse bg-[var(--warn)]'
                        : 'bg-[var(--ink-faint)]'
                  }`}
                />
                <span className="truncate font-mono text-[11px]">{proxyBadge.label}</span>
              </span>
              <span className="shrink-0 text-[10.5px] text-[var(--ink-faint)]">
                {activeServer?.proxyStatus?.mode === 'direct' ? '直连' : '代理'}
              </span>
            </button>
          </div>
        </aside>
      )}
    </div>
  );
}

function MachineMenuRow({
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
      className={`flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition ${
        active
          ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
      }`}
    >
      <div className="flex min-w-0 items-center gap-2">
        <span className={`h-2 w-2 shrink-0 rounded-full ${statusColor}`} />
        {server.isLocal ? (
          <Monitor className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.7} />
        ) : (
          <Server className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.7} />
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
      <div className="flex shrink-0 items-center gap-1.5 text-[10.5px] text-[var(--ink-faint)]">
        {server.latencyMs !== null && server.connectionState === 'connected' && (
          <span>{server.latencyMs}ms</span>
        )}
        {active && <Check className="h-3.5 w-3.5 text-[var(--ink-primary)]" />}
      </div>
    </button>
  );
}
