import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Archive,
  ArchiveRestore,
  ArrowUpDown,
  Blocks,
  Check,
  CheckCheck,
  ChevronDown,
  ChevronRight,
  Code2,
  Command,
  Download,
  FileJson,
  Folder,
  FolderOpen,
  FolderPlus,
  Gauge,
  GitBranch,
  Globe,
  Keyboard,
  MessageSquare,
  Monitor,
  Moon,
  MoreHorizontal,
  Pencil,
  Pin,
  PinOff,
  Plus,
  QrCode,
  Search,
  Server,
  Settings,
  Shield,
  SlidersHorizontal,
  SquarePen,
  Sun,
  Terminal,
  Trash2,
  X,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import { useImeComposition } from '../lib/ime';
import { downloadSessionExport } from '../lib/sessionExport';
import {
  getThreadActivityStyle,
  isSessionUnread,
  loadSidebarSortMode,
  matchesThreadSearch,
  orderSessionsWithBranches,
  resolveThreadActivity,
  saveSidebarSortMode,
  THREAD_ACTIVITY_RANK,
  type SidebarSortMode,
  type ThreadActivityContext,
  type ThreadActivityKind,
} from '../lib/threadStatus';
import { deriveSessionWorktreePath, formatWorktreeSlug } from '../lib/worktreePath';
import { collectChildSessionIds } from '../state/childSessions';
import {
  PROJECT_FILTER_NONE,
  sessionKey,
  useAppStore,
} from '../state/useAppStore';
import type { ManagedServer, ProjectSummary, SessionSummary, ThemeMode } from '../types/models';
import { AnchoredMenu, MenuItem, MenuLabel, MenuSeparator } from './Menu';
import { ConfirmDialog } from './modals/ConfirmDialog';

const MAX_COLLAPSED_THREADS = 5;

/** localStorage key for collapsed sidebar project groups (scoped by `${serverId}:${groupId}`). */
export const COLLAPSED_PROJECTS_STORAGE_KEY = 'tern.sidebar.collapsedProjects';

function loadCollapsedProjects(): Record<string, boolean> {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return {};
    const raw = window.localStorage.getItem(COLLAPSED_PROJECTS_STORAGE_KEY);
    if (!raw) return {};
    const parsed = JSON.parse(raw) as unknown;
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {};
    const out: Record<string, boolean> = {};
    for (const [k, v] of Object.entries(parsed as Record<string, unknown>)) {
      if (v === true) out[k] = true;
    }
    return out;
  } catch {
    return {};
  }
}

function saveCollapsedProjects(map: Record<string, boolean>): void {
  try {
    if (typeof window === 'undefined' || !window.localStorage) return;
    window.localStorage.setItem(COLLAPSED_PROJECTS_STORAGE_KEY, JSON.stringify(map));
  } catch {
    // ignore quota / privacy-mode failures
  }
}

/** Compact relative age label ("刚刚", "5分", "3时", "2天", "4周", "2月"). */
function compactAge(iso?: string): string {
  if (!iso || iso.startsWith('0001-')) return '';
  const ts = Date.parse(iso);
  if (Number.isNaN(ts)) return '';
  const sec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
  if (sec < 60) return '刚刚';
  if (sec < 3600) return `${Math.floor(sec / 60)}分`;
  if (sec < 86400) return `${Math.floor(sec / 3600)}时`;
  const days = Math.floor(sec / 86400);
  if (days < 7) return `${days}天`;
  if (days < 60) return `${Math.floor(days / 7)}周`;
  return `${Math.floor(days / 30)}月`;
}

type RowMenu =
  | { kind: 'thread'; id: string; anchor: HTMLElement }
  | { kind: 'project'; id: string; anchor: HTMLElement }
  | null;

export interface SidebarProps {
  showAltJumpBadges?: boolean;
  onVisibleJumpIdsChange?: (sessionIds: string[]) => void;
}

export function Sidebar({
  showAltJumpBadges = false,
  onVisibleJumpIdsChange,
}: SidebarProps = {}) {
  const sidebarWidth = useAppStore((s) => s.sidebarWidth);
  const sidebarCollapsed = useAppStore((s) => s.sidebarCollapsed);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const projectsByServer = useAppStore((s) => s.projectsByServer);
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const sessionsByServer = useAppStore((s) => s.sessionsByServer);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessionSearchQuery = useAppStore((s) => s.sessionSearchQuery);
  const parkedBySession = useAppStore((s) => s.parkedBySession);
  const unreadBySession = useAppStore((s) => s.unreadBySession);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const themeMode = useAppStore((s) => s.preferences.theme);
  const activityBySession = useAppStore((s) => s.activityBySession);
  const childSessionRegistry = useAppStore((s) => s.childSessionRegistry);
  const demoMode = useAppStore((s) => s.demoMode);

  const selectServer = useAppStore((s) => s.selectServer);
  const setProjectFilter = useAppStore((s) => s.setProjectFilter);
  const openLocalFolder = useAppStore((s) => s.openLocalFolder);
  const addProjectPath = useAppStore((s) => s.addProjectPath);
  const removeProject = useAppStore((s) => s.removeProject);
  const setSessionSearchQuery = useAppStore((s) => s.setSessionSearchQuery);
  const selectSession = useAppStore((s) => s.selectSession);
  const startNewDraft = useAppStore((s) => s.startNewDraft);
  const patchSessionMeta = useAppStore((s) => s.patchSessionMeta);
  const markSessionRead = useAppStore((s) => s.markSessionRead);
  const markAllSessionsRead = useAppStore((s) => s.markAllSessionsRead);
  const deleteSession = useAppStore((s) => s.deleteSession);
  const fetchSessionItemsForExport = useAppStore((s) => s.fetchSessionItemsForExport);
  const pushToast = useAppStore((s) => s.pushToast);
  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const setTheme = useAppStore((s) => s.setTheme);

  const [machineMenuOpen, setMachineMenuOpen] = useState(false);
  const [settingsMenuOpen, setSettingsMenuOpen] = useState(false);
  const [rowMenu, setRowMenu] = useState<RowMenu>(null);
  const [searchOpen, setSearchOpen] = useState(false);
  const [attentionOnly, setAttentionOnly] = useState(false);
  const [sortMode, setSortMode] = useState<SidebarSortMode>(() => loadSidebarSortMode());
  const [expandedGroups, setExpandedGroups] = useState<Record<string, boolean>>({});
  const [collapsedProjects, setCollapsedProjects] = useState<Record<string, boolean>>(loadCollapsedProjects);
  const [archivedOpen, setArchivedOpen] = useState(false);
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameDraft, setRenameDraft] = useState('');
  const [pendingDelete, setPendingDelete] = useState<SessionSummary | null>(null);
  const [deleting, setDeleting] = useState(false);
  const [remoteProjOpen, setRemoteProjOpen] = useState(false);
  const [remoteProjPath, setRemoteProjPath] = useState('');
  const [remoteProjName, setRemoteProjName] = useState('');
  const [addingRemoteProj, setAddingRemoteProj] = useState(false);

  const renameIme = useImeComposition();
  const searchIme = useImeComposition();
  const remoteProjIme = useImeComposition();

  const machineRef = useRef<HTMLButtonElement>(null);
  const settingsRef = useRef<HTMLButtonElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const remoteProjInputRef = useRef<HTMLInputElement>(null);

  const closeRowMenu = useCallback(() => setRowMenu(null), []);
  const closeMachineMenu = useCallback(() => setMachineMenuOpen(false), []);
  const closeSettingsMenu = useCallback(() => setSettingsMenuOpen(false), []);

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? servers[0] ?? null,
    [servers, activeServerId]
  );

  const projects = projectsByServer[activeServerId] ?? [];
  const allSessions = sessionsByServer[activeServerId] ?? [];

  const projectById = useMemo(() => {
    const map = new Map<string, ProjectSummary>();
    for (const p of projects) map.set(p.id, p);
    return map;
  }, [projects]);

  const activeSession = useMemo(
    () => allSessions.find((s) => s.session_id === activeSessionId) ?? null,
    [allSessions, activeSessionId]
  );

  const searchQuery = sessionSearchQuery.trim();

  // Subagent / Swarm-worker sessions live in the right Swarm panel, never as top-level threads.
  const childSessionIds = useMemo(
    () => collectChildSessionIds(activeServerId, allSessions, activityBySession, childSessionRegistry),
    [activeServerId, allSessions, activityBySession, childSessionRegistry]
  );

  const activityContext = useMemo<ThreadActivityContext>(() => {
    const pendingPermissionSessionIds = new Set<string>();
    for (const perm of pendingPermissions) {
      if (perm.server_id === activeServerId) {
        pendingPermissionSessionIds.add(perm.session_id);
      }
    }
    const parkedSessionIds = new Set<string>();
    const unreadSessionIds = new Set<string>();
    const prefix = `${activeServerId}::`;
    for (const [k, v] of Object.entries(parkedBySession)) {
      if (v && k.startsWith(prefix)) {
        parkedSessionIds.add(k.slice(prefix.length));
      }
    }
    for (const [k, v] of Object.entries(unreadBySession)) {
      if (v && k.startsWith(prefix)) {
        unreadSessionIds.add(k.slice(prefix.length));
      }
    }
    return {
      pendingPermissionSessionIds,
      parkedSessionIds,
      unreadSessionIds,
    };
  }, [activeServerId, pendingPermissions, parkedBySession, unreadBySession]);

  useEffect(() => {
    if (searchOpen) requestAnimationFrame(() => searchInputRef.current?.focus());
  }, [searchOpen]);

  useEffect(() => {
    if (remoteProjOpen) requestAnimationFrame(() => remoteProjInputRef.current?.focus());
  }, [remoteProjOpen]);

  useEffect(() => {
    setRemoteProjOpen(false);
    setRemoteProjPath('');
    setRemoteProjName('');
  }, [activeServerId]);

  const toggleSortMode = () => {
    setSortMode((prev) => {
      const next: SidebarSortMode = prev === 'recent' ? 'activity' : 'recent';
      saveSidebarSortMode(next);
      return next;
    });
  };

  // Count all non-child, non-archived threads that currently need attention or are unread.
  const { attentionCount, unreadCount } = useMemo(() => {
    let attention = 0;
    let unread = 0;
    for (const sess of allSessions) {
      if (sess.archived) continue;
      if (childSessionIds.has(sess.session_id) && sess.session_id !== activeSessionId) continue;
      if (resolveThreadActivity(sess, activityContext) !== 'idle') {
        attention += 1;
      }
      if (isSessionUnread(sess, activityContext.unreadSessionIds)) {
        unread += 1;
      }
    }
    return { attentionCount: attention, unreadCount: unread };
  }, [allSessions, childSessionIds, activeSessionId, activityContext]);

  // Partition non-child sessions into Pinned, Project-grouped, No-Project, and Archived.
  const { pinnedSessions, sessionsByProject, projectlessSessions, archivedSessions } = useMemo(() => {
    const projectIds = new Set(projects.map((p) => p.id));
    const byProject: Record<string, SessionSummary[]> = {};
    const projectless: SessionSummary[] = [];
    const pinned: SessionSummary[] = [];
    const archived: SessionSummary[] = [];

    for (const p of projects) {
      byProject[p.id] = [];
    }

    for (const sess of allSessions) {
      if (childSessionIds.has(sess.session_id) && sess.session_id !== activeSessionId) continue;
      const proj = sess.project_id ? projectById.get(sess.project_id) : undefined;
      if (!matchesThreadSearch(sess, searchQuery, proj)) continue;

      if (sess.archived) {
        if (!attentionOnly) {
          archived.push(sess);
        }
        continue;
      }
      if (attentionOnly && resolveThreadActivity(sess, activityContext) === 'idle') {
        continue;
      }
      if (sess.pinned) {
        pinned.push(sess);
        continue;
      }
      if (sess.project_id && projectIds.has(sess.project_id)) {
        byProject[sess.project_id].push(sess);
      } else {
        projectless.push(sess);
      }
    }

    for (const pid of Object.keys(byProject)) {
      byProject[pid] = orderSessionsWithBranches(byProject[pid], sortMode, activityContext);
    }

    return {
      pinnedSessions: orderSessionsWithBranches(pinned, sortMode, activityContext),
      sessionsByProject: byProject,
      projectlessSessions: orderSessionsWithBranches(projectless, sortMode, activityContext),
      archivedSessions: orderSessionsWithBranches(archived, 'recent', activityContext),
    };
  }, [
    projects,
    projectById,
    allSessions,
    searchQuery,
    childSessionIds,
    activeSessionId,
    sortMode,
    activityContext,
    attentionOnly,
  ]);

  const isGroupFolded = useCallback(
    (groupId: string) =>
      !searchQuery && !attentionOnly && Boolean(collapsedProjects[`${activeServerId}:${groupId}`]),
    [activeServerId, attentionOnly, collapsedProjects, searchQuery]
  );

  const toggleGroupFolded = (groupId: string) => {
    const key = `${activeServerId}:${groupId}`;
    setCollapsedProjects((prev) => {
      const next = { ...prev };
      if (next[key]) delete next[key];
      else next[key] = true;
      saveCollapsedProjects(next);
      return next;
    });
  };

  const resolveFoldedGroupActivity = (threads: SessionSummary[]) => {
    let bestKind: ThreadActivityKind = 'idle';
    let bestRank = THREAD_ACTIVITY_RANK.idle;
    let groupAttentionCount = 0;
    let groupUnreadCount = 0;
    for (const sess of threads) {
      if (isSessionUnread(sess, activityContext.unreadSessionIds)) {
        groupUnreadCount += 1;
      }
      const kind = resolveThreadActivity(sess, activityContext);
      if (kind === 'idle') continue;
      groupAttentionCount += 1;
      const rank = THREAD_ACTIVITY_RANK[kind];
      if (rank < bestRank) {
        bestRank = rank;
        bestKind = kind;
      }
    }
    if (bestKind === 'idle') return null;
    return {
      kind: bestKind,
      style: getThreadActivityStyle(bestKind),
      attentionCount: groupAttentionCount,
      unreadCount: groupUnreadCount,
    };
  };

  const renderFoldIcon = (
    groupId: string,
    label: string,
    Icon: typeof Folder,
    iconClass: string
  ) => {
    const folded = isGroupFolded(groupId);
    return (
      <button
        type="button"
        data-testid={`toggle-project-group-${groupId}`}
        onClick={(e) => {
          e.stopPropagation();
          toggleGroupFolded(groupId);
        }}
        aria-expanded={!folded}
        aria-label={folded ? `展开项目组 ${label}` : `收起项目组 ${label}`}
        title={folded ? '展开' : '收起'}
        className="flex h-5 w-5 shrink-0 items-center justify-center rounded-md hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
      >
        {folded ? (
          <ChevronRight className="h-3.5 w-3.5 text-[var(--ink-secondary)]" strokeWidth={1.8} />
        ) : (
          <>
            <Icon className={`h-[15px] w-[15px] group-hover:hidden ${iconClass}`} strokeWidth={1.6} />
            <ChevronDown
              className="hidden h-3.5 w-3.5 text-[var(--ink-secondary)] group-hover:block"
              strokeWidth={1.8}
            />
          </>
        )}
      </button>
    );
  };

  // Compute exact top 9 visible non-archived session IDs matching rendered Sidebar order for Alt+1..9
  const visibleJumpIds = useMemo(() => {
    const ids: string[] = [];
    const pushIfRoom = (sess: SessionSummary) => {
      if (ids.length < 9) ids.push(sess.session_id);
    };
    for (const sess of pinnedSessions) pushIfRoom(sess);
    for (const proj of projects) {
      if (isGroupFolded(proj.id)) continue;
      const threads = sessionsByProject[proj.id] ?? [];
      const isExpanded = Boolean(expandedGroups[proj.id] || searchQuery || attentionOnly);
      const visible = isExpanded ? threads : threads.slice(0, MAX_COLLAPSED_THREADS);
      for (const sess of visible) pushIfRoom(sess);
    }
    if (!isGroupFolded('__none__')) {
      const noneExpanded = Boolean(expandedGroups['__none__'] || searchQuery || attentionOnly);
      const visibleNone = noneExpanded
        ? projectlessSessions
        : projectlessSessions.slice(0, MAX_COLLAPSED_THREADS);
      for (const sess of visibleNone) pushIfRoom(sess);
    }
    return ids;
  }, [
    pinnedSessions,
    projects,
    sessionsByProject,
    projectlessSessions,
    expandedGroups,
    isGroupFolded,
    searchQuery,
    attentionOnly,
  ]);

  const jumpIndexBySessionId = useMemo(() => {
    const map = new Map<string, number>();
    visibleJumpIds.forEach((id, idx) => map.set(id, idx + 1));
    return map;
  }, [visibleJumpIds]);

  useEffect(() => {
    onVisibleJumpIdsChange?.(visibleJumpIds);
  }, [visibleJumpIds, onVisibleJumpIdsChange]);

  const proxyBadge = useMemo(() => {
    const p = activeServer?.proxyStatus;
    if (!p) return { label: '未知', tone: 'muted' as const };
    if (p.reload_pending) return { label: '待重载', tone: 'warn' as const };
    if (p.mode === 'direct' || !p.enabled) return { label: '直连', tone: 'muted' as const };
    const fallback = p.mode === 'env' ? '环境变量' : '系统代理';
    const host = (p.https_proxy || p.http_proxy || p.all_proxy || fallback)
      .replace(/^https?:\/\//i, '')
      .replace(/\/$/, '');
    return { label: host || fallback, tone: 'ok' as const };
  }, [activeServer]);

  const proxyDotClass =
    proxyBadge.tone === 'ok'
      ? 'bg-[var(--ok)]'
      : proxyBadge.tone === 'warn'
        ? 'agy-pulse bg-[var(--warn)]'
        : 'bg-[var(--ink-faint)]';

  const handleExportSession = async (sess: SessionSummary, format: 'md' | 'json') => {
    const sk = sessionKey(activeServerId, sess.session_id);
    const localItems = useAppStore.getState().chatItemsBySession[sk] ?? [];
    await downloadSessionExport({
      server: activeServer,
      demoMode,
      session: sess,
      localItems,
      loadLocalItems: async () => {
        pushToast({ kind: 'info', title: '正在加载本地完整对话记录…' });
        return fetchSessionItemsForExport(activeServerId, sess.session_id);
      },
      format: format === 'md' ? 'markdown' : 'json',
      pushToast,
    });
  };

  const toggleGroupExpanded = (groupId: string) => {
    setExpandedGroups((prev) => ({ ...prev, [groupId]: !prev[groupId] }));
  };

  const commitRename = (sessId: string) => {
    const clean = renameDraft.trim();
    const current = allSessions.find((s) => s.session_id === sessId);
    setRenamingId(null);
    if (clean && clean !== current?.title) {
      void patchSessionMeta(activeServerId, sessId, { title: clean });
    }
  };

  const handleAddRemoteProject = async () => {
    const cleanPath = remoteProjPath.trim();
    if (!cleanPath) return;
    setAddingRemoteProj(true);
    try {
      await addProjectPath(cleanPath, remoteProjName.trim() || undefined);
      setRemoteProjPath('');
      setRemoteProjName('');
      setRemoteProjOpen(false);
    } finally {
      setAddingRemoteProj(false);
    }
  };

  const handleConfirmDelete = async () => {
    if (!pendingDelete) return;
    setDeleting(true);
    try {
      await deleteSession(activeServerId, pendingDelete.session_id);
      setPendingDelete(null);
    } finally {
      setDeleting(false);
    }
  };

  const menuThread =
    rowMenu?.kind === 'thread' ? allSessions.find((s) => s.session_id === rowMenu.id) ?? null : null;
  const menuProject: ProjectSummary | null =
    rowMenu?.kind === 'project' ? projects.find((p) => p.id === rowMenu.id) ?? null : null;

  const renderThreadRow = (
    sess: SessionSummary,
    isBranchChild: boolean,
    opts?: { showProjectHint?: boolean; compactIndent?: boolean }
  ) => {
    const isSelected = sess.session_id === activeSessionId;
    const isRenaming = renamingId === sess.session_id;
    const activity = resolveThreadActivity(sess, activityContext);
    const activityStyle = getThreadActivityStyle(activity);
    const menuOpenHere = rowMenu?.kind === 'thread' && rowMenu.id === sess.session_id;
    const age = compactAge(sess.updated_at || sess.created_at);
    const proj = sess.project_id ? projectById.get(sess.project_id) : undefined;
    const effectiveWorktreePath = deriveSessionWorktreePath(sess, proj?.path);
    const worktreeSlug = formatWorktreeSlug(effectiveWorktreePath, { stripWorktreePrefix: true });
    const projHint = opts?.showProjectHint && proj ? proj.name : '';

    return (
      <div
        key={sess.session_id}
        data-testid={`thread-row-${sess.session_id}`}
        className={`group relative flex h-[30px] items-center gap-1.5 rounded-[9px] pr-1 transition ${
          isBranchChild ? 'pl-[40px]' : opts?.compactIndent ? 'pl-[12px]' : 'pl-[28px]'
        } ${
          isSelected || menuOpenHere
            ? 'bg-[var(--bg-surface-active)] font-medium text-[var(--ink-primary)]'
            : activity === 'unread'
              ? 'font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]'
              : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
        }`}
      >
        {activityStyle.show && (
          <span
            aria-label={activityStyle.labelZh}
            title={activityStyle.labelZh}
            data-testid={`thread-status-dot-${activity}`}
            className={`h-1.5 w-1.5 shrink-0 rounded-full ${activityStyle.dotClass}`}
          />
        )}
        {sess.pinned && !activityStyle.show && (
          <Pin
            className="h-2.5 w-2.5 shrink-0 text-[var(--ink-faint)]"
            strokeWidth={1.8}
            aria-label="已置顶对话"
          />
        )}
        {(isBranchChild || sess.parent_session_id) && (
          <GitBranch
            className="h-3 w-3 shrink-0 text-[var(--ink-faint)]"
            strokeWidth={1.7}
            aria-label="分支对话"
          />
        )}

        {isRenaming ? (
          <input
            autoFocus
            aria-label="重命名对话"
            value={renameDraft}
            onChange={(e) => setRenameDraft(e.target.value)}
            onBlur={() => commitRename(sess.session_id)}
            {...renameIme.compositionProps}
            onKeyDown={(e) => {
              if (renameIme.isComposing(e)) return;
              if (e.key === 'Enter') commitRename(sess.session_id);
              else if (e.key === 'Escape') setRenamingId(null);
            }}
            className="mr-1 w-full rounded-md border border-[var(--border-focus)] bg-[var(--bg-canvas)] px-1.5 py-0.5 text-[12.5px] text-[var(--ink-primary)] focus:outline-none"
          />
        ) : (
          <button
            type="button"
            onClick={() => void selectSession(activeServerId, sess.session_id)}
            onDoubleClick={() => {
              setRenamingId(sess.session_id);
              setRenameDraft(sess.title || '');
            }}
            title={
              [
                sess.title || `对话 ${sess.session_id.slice(0, 8)}`,
                projHint ? `项目: ${projHint}` : null,
                effectiveWorktreePath ? `Worktree: ${effectiveWorktreePath}` : null,
              ]
                .filter(Boolean)
                .join(' · ')
            }
            className="flex min-w-0 flex-1 items-center gap-1.5 text-left"
          >
            <span className="codex-fade-mask block min-w-0 flex-1 overflow-hidden whitespace-nowrap text-[13px] leading-[18px]">
              {sess.title || `对话 ${sess.session_id.slice(0, 8)}`}
            </span>
            {worktreeSlug && (
              <span
                data-testid={`thread-worktree-${sess.session_id}`}
                title={`Worktree: ${effectiveWorktreePath}`}
                className="max-w-[96px] shrink-0 truncate rounded bg-[var(--bg-surface-subtle)] px-1 py-0.2 font-mono text-[9.5px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]"
              >
                wt:{worktreeSlug}
              </span>
            )}
            {sess.pool === 'sandbox' && (
              <Shield className="h-3 w-3 shrink-0 text-[var(--ok)]" aria-label="Sandbox 对话" />
            )}
          </button>
        )}

        {!isRenaming && (
          <div className="relative flex h-6 w-7 shrink-0 items-center justify-end">
            {showAltJumpBadges && jumpIndexBySessionId.has(sess.session_id) ? (
              <kbd
                data-testid={`alt-jump-badge-${jumpIndexBySessionId.get(sess.session_id)}`}
                aria-label={`Alt+${jumpIndexBySessionId.get(sess.session_id)}`}
                className="inline-flex h-[18px] min-w-[18px] items-center justify-center rounded border border-[var(--border-card)] bg-[var(--bg-surface)] px-1 font-mono text-[10px] font-semibold leading-none text-[var(--ink-primary)] shadow-[var(--shadow-card)]"
              >
                {jumpIndexBySessionId.get(sess.session_id)}
              </kbd>
            ) : (
              <>
                {age && (
                  <span
                    className={`pr-1 text-[11px] font-normal tabular-nums text-[var(--ink-faint)] ${
                      menuOpenHere ? 'hidden' : 'group-hover:hidden'
                    }`}
                  >
                    {age}
                  </span>
                )}
                <button
                  type="button"
                  aria-label="对话操作"
                  title="更多操作"
                  onClick={(e) => {
                    e.stopPropagation();
                    const anchor = e.currentTarget;
                    setRowMenu((cur) =>
                      cur?.kind === 'thread' && cur.id === sess.session_id
                        ? null
                        : { kind: 'thread', id: sess.session_id, anchor }
                    );
                  }}
                  className={`absolute right-0 h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)] ${
                    menuOpenHere ? 'flex' : 'hidden group-hover:flex'
                  }`}
                >
                  <MoreHorizontal className="h-3.5 w-3.5" />
                </button>
              </>
            )}
          </div>
        )}
      </div>
    );
  };

  const renderGroupThreads = (groupId: string, threads: SessionSummary[]) => {
    const isExpanded = Boolean(expandedGroups[groupId] || searchQuery || attentionOnly);
    const visible = isExpanded ? threads : threads.slice(0, MAX_COLLAPSED_THREADS);
    const hiddenCount = threads.length - visible.length;
    const visibleIds = new Set(visible.map((t) => t.session_id));
    if (visible.length === 0) return null;
    return (
      <div className="mt-0.5 space-y-0.5">
        {visible.map((sess) =>
          renderThreadRow(sess, Boolean(sess.parent_session_id && visibleIds.has(sess.parent_session_id)))
        )}
        {hiddenCount > 0 && (
          <button
            type="button"
            onClick={() => toggleGroupExpanded(groupId)}
            className="flex h-7 w-full items-center pl-[28px] text-left text-[12px] text-[var(--ink-faint)] transition hover:text-[var(--ink-primary)]"
          >
            展开显示 ({hiddenCount})
          </button>
        )}
        {isExpanded && !searchQuery && !attentionOnly && threads.length > MAX_COLLAPSED_THREADS && (
          <button
            type="button"
            onClick={() => toggleGroupExpanded(groupId)}
            className="flex h-7 w-full items-center pl-[28px] text-left text-[12px] text-[var(--ink-faint)] transition hover:text-[var(--ink-primary)]"
          >
            收起
          </button>
        )}
      </div>
    );
  };

  if (sidebarCollapsed) return null;

  const machineLabel = activeServer?.isLocal ? '此电脑（本地）' : activeServer?.name || '此电脑（本地）';
  const noProjectSelected =
    (!activeSession && draftProjectId === PROJECT_FILTER_NONE) ||
    Boolean(activeSession && !activeSession.project_id) ||
    selectedProjectFilter === PROJECT_FILTER_NONE;

  const themeOptions: { id: ThemeMode; label: string; aria: string; icon: typeof Sun }[] = [
    { id: 'system', label: '系统', aria: '跟随系统主题', icon: Monitor },
    { id: 'light', label: '浅色', aria: '浅色主题', icon: Sun },
    { id: 'dark', label: '深色', aria: '深色主题', icon: Moon },
  ];

  const showArchivedList = archivedOpen || (Boolean(searchQuery) && archivedSessions.length > 0);

  return (
    <aside
      aria-label="对话侧边栏"
      style={{ width: sidebarWidth }}
      className="flex h-full shrink-0 select-none flex-col bg-[var(--bg-shell)]"
    >
      {/* Top: machine switcher (workspace-style) */}
      <div className="px-2 pt-1.5 pb-1">
        <button
          ref={machineRef}
          type="button"
          data-testid="machine-switcher-trigger"
          aria-label="切换设备"
          aria-expanded={machineMenuOpen}
          onClick={() => setMachineMenuOpen((v) => !v)}
          className="flex w-full items-center gap-2 rounded-[10px] px-2.5 py-1.5 text-left transition hover:bg-[var(--bg-surface-hover)]"
        >
          <span className="relative flex h-6 w-6 shrink-0 items-center justify-center rounded-lg bg-[var(--bg-surface)] ring-1 ring-[var(--border-subtle)]">
            {activeServer?.isLocal !== false ? (
              <Monitor className="h-3.5 w-3.5 text-[var(--ink-secondary)]" strokeWidth={1.7} />
            ) : (
              <Server className="h-3.5 w-3.5 text-[var(--ink-secondary)]" strokeWidth={1.7} />
            )}
            <span
              className={`absolute -bottom-0.5 -right-0.5 h-2 w-2 rounded-full ring-2 ring-[var(--bg-shell)] ${
                activeServer?.connectionState === 'connected'
                  ? 'bg-[var(--ok)]'
                  : activeServer?.connectionState === 'connecting' ||
                      activeServer?.connectionState === 'reconnecting'
                    ? 'agy-pulse bg-[var(--warn)]'
                    : 'bg-[var(--danger)]'
              }`}
            />
          </span>
          <span className="min-w-0 flex-1 truncate text-[13.5px] font-semibold tracking-[-0.01em] text-[var(--ink-primary)]">
            {machineLabel}
          </span>
          <ChevronDown className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
        </button>

        <AnchoredMenu
          anchor={machineRef.current}
          open={machineMenuOpen}
          onClose={closeMachineMenu}
          width={264}
          testId="machine-switcher-popover"
          ariaLabel="设备列表"
        >
          <MenuLabel>切换计算设备</MenuLabel>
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
          <MenuSeparator />
          <MenuItem
            icon={Plus}
            label="添加远程服务器…"
            onSelect={() => {
              setMachineMenuOpen(false);
              setActiveModal('add-server');
            }}
          />
          {activeServer?.isLocal && (
            <MenuItem
              icon={QrCode}
              label="手机配对二维码"
              hint="用 Tern Android 扫码直连此电脑"
              onSelect={() => {
                setMachineMenuOpen(false);
                setActiveModal('pairing-qr');
              }}
            />
          )}
        </AnchoredMenu>
      </div>

      {/* Primary actions: New chat + Search (Codex order) */}
      <div className="space-y-0.5 px-2 pb-2">
        <div className="flex items-center gap-0.5">
          <button
            type="button"
            onClick={() => startNewDraft()}
            aria-label="新建对话"
            title="新建对话 (Ctrl+N)"
            className="group flex h-8 flex-1 items-center gap-2.5 rounded-[10px] px-2.5 text-[13.5px] text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            <SquarePen className="h-[15px] w-[15px] text-[var(--ink-secondary)]" strokeWidth={1.65} />
            <span className="flex-1 text-left">新建对话</span>
            <kbd className="hidden rounded-md px-1 text-[10.5px] font-normal text-[var(--ink-faint)] group-hover:inline">
              Ctrl N
            </kbd>
          </button>
          <button
            type="button"
            onClick={() => setActiveModal('new-session')}
            title="新建高级选项（Sandbox / 附加目录）"
            aria-label="新建对话高级选项"
            className="flex h-8 w-8 shrink-0 items-center justify-center rounded-[10px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <SlidersHorizontal className="h-3.5 w-3.5" strokeWidth={1.65} />
          </button>
        </div>

        {searchOpen || searchQuery.length > 0 ? (
          <div className="relative flex h-8 items-center">
            <Search
              className="pointer-events-none absolute left-2.5 h-[15px] w-[15px] text-[var(--ink-faint)]"
              strokeWidth={1.65}
            />
            <input
              ref={searchInputRef}
              type="text"
              data-testid="sidebar-search-input"
              data-sidebar-filter="true"
              aria-label="搜索对话输入框"
              value={sessionSearchQuery}
              onChange={(e) => setSessionSearchQuery(e.target.value)}
              {...searchIme.compositionProps}
              onKeyDown={(e) => {
                if (searchIme.isComposing(e)) return;
                if (e.key === 'Escape') {
                  setSessionSearchQuery('');
                  setSearchOpen(false);
                }
              }}
              onBlur={() => {
                if (!sessionSearchQuery) setSearchOpen(false);
              }}
              placeholder="筛选标题、项目或分支…"
              className="h-8 w-full rounded-[10px] bg-[var(--bg-surface)] pl-8 pr-7 text-[12.5px] text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)] placeholder:text-[var(--ink-faint)] focus:ring-[var(--border-focus)] focus:outline-none"
            />
            <button
              type="button"
              onMouseDown={(e) => e.preventDefault()}
              onClick={() => {
                setSessionSearchQuery('');
                setSearchOpen(false);
              }}
              aria-label="清除搜索"
              className="absolute right-2 rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
            >
              <X className="h-3 w-3" />
            </button>
          </div>
        ) : (
          <button
            type="button"
            data-testid="sidebar-search-trigger"
            onClick={() => setSearchOpen(true)}
            aria-label="搜索对话"
            title="筛选对话 (Ctrl+Shift+F)"
            className="group flex h-8 w-full items-center gap-2.5 rounded-[10px] px-2.5 text-[13.5px] text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            <Search className="h-[15px] w-[15px] text-[var(--ink-secondary)]" strokeWidth={1.65} />
            <span className="flex-1 text-left">搜索</span>
            <kbd className="hidden rounded-md px-1 text-[10px] font-normal text-[var(--ink-faint)] group-hover:inline">
              Ctrl ⇧ F
            </kbd>
          </button>
        )}
        {/* Segmented Attention Filter: All vs Needs Attention */}
        <div
          data-testid="sidebar-attention-filter"
          role="group"
          aria-label="按待处理状态筛选对话"
          className="mt-1 grid grid-cols-2 gap-0.5 rounded-[9px] bg-[var(--bg-surface-subtle)] p-0.5 ring-1 ring-[var(--border-subtle)]"
        >
          <button
            type="button"
            aria-pressed={!attentionOnly}
            onClick={() => setAttentionOnly(false)}
            className={`flex h-6 items-center justify-center rounded-[7px] text-[11.5px] font-medium transition ${
              !attentionOnly
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
            }`}
          >
            全部
          </button>
          <button
            type="button"
            aria-pressed={attentionOnly}
            onClick={() => setAttentionOnly(true)}
            className={`flex h-6 items-center justify-center gap-1 rounded-[7px] text-[11.5px] font-medium transition ${
              attentionOnly
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
            }`}
          >
            <span>待处理</span>
            {attentionCount > 0 && (
              <span
                className={`rounded-full px-1.5 py-0.2 font-mono text-[10px] leading-tight tabular-nums ${
                  attentionOnly
                    ? 'bg-[var(--accent-soft)] text-[var(--accent-ink)]'
                    : 'bg-[var(--warn-soft)] text-[var(--warn)]'
                }`}
              >
                {attentionCount}
              </span>
            )}
          </button>
        </div>
      </div>

      {/* Scrollable Thread Tree: Pinned + Projects + No Project + Archived */}
      <div className="min-h-0 flex-1 overflow-y-auto px-2 pb-2">
        {/* Pinned Section */}
        {pinnedSessions.length > 0 && (
          <div data-testid="pinned-threads-section" className="mb-3">
            <div className="mb-1 flex h-6 items-center gap-1.5 pl-2.5 pr-1">
              <Pin className="h-3 w-3 text-[var(--ink-faint)]" strokeWidth={1.75} />
              <span className="text-[11.5px] font-medium text-[var(--ink-faint)]">
                置顶 ({pinnedSessions.length})
              </span>
            </div>
            <div className="space-y-0.5">
              {pinnedSessions.map((sess) =>
                renderThreadRow(sess, false, { showProjectHint: true, compactIndent: true })
              )}
            </div>
          </div>
        )}

        {/* Projects Header: Mark all read + Sort toggle + Add Folder / Remote Project */}
        <div className="mb-1 flex h-6 items-center justify-between gap-1 pl-2.5 pr-1">
          <span className="text-[11.5px] font-medium text-[var(--ink-faint)]">项目</span>
          <div className="flex items-center gap-0.5">
            {unreadCount > 0 && (
              <button
                type="button"
                data-testid="mark-all-read-btn"
                title={`将全部 ${unreadCount} 条未读对话标为已读`}
                onClick={() => void markAllSessionsRead(activeServerId)}
                className="inline-flex h-5 items-center gap-0.5 whitespace-nowrap rounded-md px-1.5 text-[10.5px] font-medium text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <CheckCheck className="h-2.5 w-2.5 shrink-0" strokeWidth={1.85} />
                <span>全部标为已读</span>
              </button>
            )}
            <button
              type="button"
              data-testid="sidebar-sort-toggle"
              aria-label="切换对话排序方式"
              title={
                sortMode === 'activity'
                  ? '当前按活跃优先级排序（待审批 > 失败 > 运行 > 未读 > 最近），点击切换为按最近时间'
                  : '当前按最近时间排序，点击切换为按活跃优先级（待审批 / 失败 / 运行置前）'
              }
              onClick={toggleSortMode}
              className={`inline-flex h-5 items-center gap-1 rounded-md px-1.5 text-[10.5px] font-medium transition ${
                sortMode === 'activity'
                  ? 'bg-[var(--accent-soft)] text-[var(--accent-ink)]'
                  : 'text-[var(--ink-faint)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
              }`}
            >
              <ArrowUpDown className="h-2.5 w-2.5" strokeWidth={1.85} />
              <span>{sortMode === 'activity' ? '活跃' : '最近'}</span>
            </button>

            {activeServer?.isLocal ? (
              <button
                type="button"
                onClick={() => void openLocalFolder()}
                title="打开本地文件夹"
                aria-label="打开本地文件夹"
                className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <FolderPlus className="h-3.5 w-3.5" strokeWidth={1.65} />
              </button>
            ) : (
              <button
                type="button"
                onClick={() => setRemoteProjOpen((v) => !v)}
                title="添加远程项目路径"
                aria-label="添加远程项目"
                aria-expanded={remoteProjOpen}
                className={`flex h-6 w-6 items-center justify-center rounded-md transition ${
                  remoteProjOpen
                    ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                    : 'text-[var(--ink-faint)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                }`}
              >
                <FolderPlus className="h-3.5 w-3.5" strokeWidth={1.65} />
              </button>
            )}
          </div>
        </div>

        {/* Inline Remote +Project Input Card */}
        {!activeServer?.isLocal && remoteProjOpen && (
          <div
            data-testid="remote-add-project-card"
            className="mb-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2 shadow-[var(--shadow-card)]"
          >
            <div className="mb-1.5 flex items-center justify-between text-[11px] font-medium text-[var(--ink-secondary)]">
              <span>添加远程项目路径</span>
              <button
                type="button"
                aria-label="关闭添加远程项目"
                onClick={() => setRemoteProjOpen(false)}
                className="rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
              >
                <X className="h-3 w-3" />
              </button>
            </div>
            <div className="space-y-1.5">
              <input
                ref={remoteProjInputRef}
                type="text"
                aria-label="远程项目路径"
                value={remoteProjPath}
                onChange={(e) => setRemoteProjPath(e.target.value)}
                {...remoteProjIme.compositionProps}
                onKeyDown={(e) => {
                  if (remoteProjIme.isComposing(e)) return;
                  if (e.key === 'Enter' && remoteProjPath.trim()) {
                    e.preventDefault();
                    void handleAddRemoteProject();
                  } else if (e.key === 'Escape') {
                    setRemoteProjOpen(false);
                  }
                }}
                placeholder="/home/user/workspace/app"
                className="h-7 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 font-mono text-[11.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:outline-none"
              />
              <div className="flex items-center gap-1.5">
                <input
                  type="text"
                  aria-label="远程项目显示名称"
                  value={remoteProjName}
                  onChange={(e) => setRemoteProjName(e.target.value)}
                  {...remoteProjIme.compositionProps}
                  onKeyDown={(e) => {
                    if (remoteProjIme.isComposing(e)) return;
                    if (e.key === 'Enter' && remoteProjPath.trim()) {
                      e.preventDefault();
                      void handleAddRemoteProject();
                    } else if (e.key === 'Escape') {
                      setRemoteProjOpen(false);
                    }
                  }}
                  placeholder="名称（可选）"
                  className="h-7 min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 text-[11.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:outline-none"
                />
                <button
                  type="button"
                  disabled={addingRemoteProj || !remoteProjPath.trim()}
                  onClick={() => void handleAddRemoteProject()}
                  className="h-7 shrink-0 rounded-lg bg-[var(--ink-primary)] px-2.5 text-[11.5px] font-medium text-[var(--bg-surface)] transition hover:opacity-90 disabled:opacity-40"
                >
                  {addingRemoteProj ? '添加中…' : '添加'}
                </button>
              </div>
            </div>
          </div>
        )}

        <div className="space-y-2.5">
          {projects.map((proj) => {
            const projThreads = sessionsByProject[proj.id] ?? [];
            if (attentionOnly && projThreads.length === 0) return null;
            const isProjectSelected =
              activeSession?.project_id === proj.id ||
              (!activeSession && draftProjectId === proj.id) ||
              selectedProjectFilter === proj.id;
            const menuOpenHere = rowMenu?.kind === 'project' && rowMenu.id === proj.id;
            const folded = isGroupFolded(proj.id);
            const foldedActivity = folded ? resolveFoldedGroupActivity(projThreads) : null;
            const hideBranchForFolded = Boolean(folded && projThreads.length > 0 && foldedActivity);

            return (
              <div key={proj.id} data-testid={`project-group-${proj.id}`}>
                <div
                  className={`group flex h-[32px] items-center justify-between gap-1 rounded-[10px] pl-2 pr-1 transition ${
                    isProjectSelected
                      ? 'font-medium text-[var(--ink-primary)]'
                      : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]'
                  } hover:bg-[var(--bg-surface-hover)] ${menuOpenHere ? 'bg-[var(--bg-surface-hover)]' : ''}`}
                >
                  {renderFoldIcon(
                    proj.id,
                    proj.name,
                    isProjectSelected ? FolderOpen : Folder,
                    isProjectSelected ? 'text-[var(--ink-secondary)]' : 'text-[var(--ink-muted)]'
                  )}
                  <button
                    type="button"
                    onClick={() => {
                      setProjectFilter(proj.id);
                      if (!activeSessionId) {
                        startNewDraft({ projectId: proj.id, focusComposer: false });
                      }
                    }}
                    title={proj.git_branch ? `${proj.path} (${proj.git_branch})` : proj.path}
                    className="flex min-w-0 flex-1 items-center gap-2 text-left"
                  >
                    <span className="min-w-0 truncate text-[13.5px] leading-[18px]">{proj.name}</span>
                    {proj.git_branch && !hideBranchForFolded && (
                      <span
                        data-testid={`project-branch-${proj.id}`}
                        className="inline-flex max-w-[74px] shrink-0 items-center gap-0.5 rounded-md bg-[var(--bg-surface-subtle)] px-1.5 py-0.2 font-mono text-[10px] font-normal text-[var(--ink-faint)] ring-1 ring-[var(--border-subtle)] group-hover:hidden"
                      >
                        <GitBranch className="h-2.5 w-2.5 shrink-0 opacity-75" strokeWidth={1.75} />
                        <span className="truncate">{proj.git_branch}</span>
                      </span>
                    )}
                    {proj.dirty_count > 0 && (
                      <span
                        title={`${proj.dirty_count} 个未提交变更`}
                        className="h-1.5 w-1.5 shrink-0 rounded-full bg-[var(--warn)]"
                      />
                    )}
                    {foldedActivity && (
                      <span
                        data-testid={`project-group-activity-${proj.id}`}
                        data-activity-kind={foldedActivity.kind}
                        title={
                          [
                            foldedActivity.style.labelZh,
                            foldedActivity.attentionCount > 1
                              ? `${foldedActivity.attentionCount} 项待处理`
                              : null,
                            foldedActivity.unreadCount > 0
                              ? `${foldedActivity.unreadCount} 条未读`
                              : null,
                          ]
                            .filter(Boolean)
                            .join(' · ')
                        }
                        aria-label={foldedActivity.style.labelZh}
                        className={`h-2 w-2 shrink-0 rounded-full ${foldedActivity.style.dotClass}`}
                      />
                    )}
                    {folded && foldedActivity && foldedActivity.unreadCount > 0 && (
                      <span
                        data-testid={`project-group-unread-${proj.id}`}
                        title={`${foldedActivity.unreadCount} 条未读`}
                        className="shrink-0 rounded-full bg-[var(--ok-soft)] px-1 font-mono text-[9.5px] font-semibold leading-tight tabular-nums text-[var(--ok)]"
                      >
                        {foldedActivity.unreadCount}
                      </span>
                    )}
                    {folded && projThreads.length > 0 && (
                      <span
                        data-testid={`project-group-count-${proj.id}`}
                        className="shrink-0 text-[11px] font-normal tabular-nums text-[var(--ink-faint)]"
                      >
                        {projThreads.length}
                      </span>
                    )}
                  </button>

                  <div className={`shrink-0 items-center gap-0.5 ${menuOpenHere ? 'flex' : 'hidden group-hover:flex'}`}>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        setRowMenu((cur) =>
                          cur?.kind === 'project' && cur.id === proj.id
                            ? null
                            : { kind: 'project', id: proj.id, anchor: e.currentTarget }
                        );
                      }}
                      title="项目操作"
                      aria-label={`${proj.name} 项目操作`}
                      className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                    >
                      <MoreHorizontal className="h-3.5 w-3.5" />
                    </button>
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        startNewDraft({ projectId: proj.id });
                      }}
                      title={`在 ${proj.name} 中新建对话`}
                      aria-label={`在 ${proj.name} 中新建对话`}
                      className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                    >
                      <SquarePen className="h-3.5 w-3.5" strokeWidth={1.7} />
                    </button>
                  </div>
                </div>

                {!folded && renderGroupThreads(proj.id, projThreads)}
              </div>
            );
          })}

          {/* Dedicated No Project Group */}
          {(!attentionOnly || projectlessSessions.length > 0) && (() => {
            const noneFolded = isGroupFolded('__none__');
            const noneFoldedActivity = noneFolded
              ? resolveFoldedGroupActivity(projectlessSessions)
              : null;
            return (
              <div data-testid="project-group-none">
                <div
                  className={`group flex h-[32px] items-center justify-between gap-1 rounded-[10px] pl-2 pr-1 transition hover:bg-[var(--bg-surface-hover)] ${
                    noProjectSelected
                      ? 'font-medium text-[var(--ink-primary)]'
                      : 'text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]'
                  }`}
                >
                  {renderFoldIcon('__none__', '无项目', MessageSquare, 'text-[var(--ink-muted)]')}
                  <button
                    type="button"
                    aria-label="无项目"
                    onClick={() => {
                      setProjectFilter(PROJECT_FILTER_NONE);
                      if (!activeSessionId) {
                        startNewDraft({ projectId: PROJECT_FILTER_NONE, focusComposer: false });
                      }
                    }}
                    className="flex min-w-0 flex-1 items-center gap-2 text-left"
                  >
                    <span className="truncate text-[13.5px] leading-[18px]">无项目</span>
                    {noneFoldedActivity && (
                      <span
                        data-testid="project-group-activity-__none__"
                        data-activity-kind={noneFoldedActivity.kind}
                        title={
                          [
                            noneFoldedActivity.style.labelZh,
                            noneFoldedActivity.attentionCount > 1
                              ? `${noneFoldedActivity.attentionCount} 项待处理`
                              : null,
                            noneFoldedActivity.unreadCount > 0
                              ? `${noneFoldedActivity.unreadCount} 条未读`
                              : null,
                          ]
                            .filter(Boolean)
                            .join(' · ')
                        }
                        aria-label={noneFoldedActivity.style.labelZh}
                        className={`h-2 w-2 shrink-0 rounded-full ${noneFoldedActivity.style.dotClass}`}
                      />
                    )}
                    {noneFolded && noneFoldedActivity && noneFoldedActivity.unreadCount > 0 && (
                      <span
                        data-testid="project-group-unread-__none__"
                        title={`${noneFoldedActivity.unreadCount} 条未读`}
                        className="shrink-0 rounded-full bg-[var(--ok-soft)] px-1 font-mono text-[9.5px] font-semibold leading-tight tabular-nums text-[var(--ok)]"
                      >
                        {noneFoldedActivity.unreadCount}
                      </span>
                    )}
                    {noneFolded && projectlessSessions.length > 0 && (
                      <span
                        data-testid="project-group-count-__none__"
                        className="shrink-0 text-[11px] font-normal tabular-nums text-[var(--ink-faint)]"
                      >
                        {projectlessSessions.length}
                      </span>
                    )}
                  </button>
                  <div className="hidden shrink-0 items-center group-hover:flex">
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        startNewDraft({ projectId: PROJECT_FILTER_NONE });
                      }}
                      title="新建无项目对话"
                      aria-label="新建无项目对话"
                      className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
                    >
                      <SquarePen className="h-3.5 w-3.5" strokeWidth={1.7} />
                    </button>
                  </div>
                </div>
                {!noneFolded && renderGroupThreads('__none__', projectlessSessions)}
              </div>
            );
          })()}

          {attentionOnly &&
            pinnedSessions.length === 0 &&
            projectlessSessions.length === 0 &&
            projects.every((p) => (sessionsByProject[p.id] ?? []).length === 0) && (
              <div
                data-testid="attention-empty-state"
                className="rounded-xl border border-dashed border-[var(--border-subtle)] px-3 py-5 text-center text-[12px] text-[var(--ink-faint)]"
              >
                <div>当前没有待处理会话</div>
                <button
                  type="button"
                  onClick={() => setAttentionOnly(false)}
                  className="mt-2 rounded-md bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                >
                  显示全部会话
                </button>
              </div>
            )}

          {!attentionOnly && projects.length === 0 && projectlessSessions.length === 0 && pinnedSessions.length === 0 && (
            <div className="px-3 py-6 text-center text-[12px] text-[var(--ink-faint)]">
              {searchQuery ? '没有匹配的对话' : '打开一个文件夹，或直接在右侧输入开始对话'}
            </div>
          )}

          {/* Collapsible Archived Drawer */}
          {archivedSessions.length > 0 && (
            <div data-testid="archived-threads-section" className="border-t border-[var(--border-subtle)] pt-2">
              <button
                type="button"
                data-testid="archived-section-toggle"
                aria-expanded={showArchivedList}
                onClick={() => setArchivedOpen((v) => !v)}
                className="flex h-7 w-full items-center gap-1.5 rounded-lg px-2 text-left text-[11.5px] font-medium text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-secondary)]"
              >
                {showArchivedList ? (
                  <ChevronDown className="h-3.5 w-3.5 shrink-0" />
                ) : (
                  <ChevronRight className="h-3.5 w-3.5 shrink-0" />
                )}
                <Archive className="h-3 w-3 shrink-0" />
                <span>已归档 ({archivedSessions.length})</span>
              </button>

              {showArchivedList && (
                <div className="mt-1 space-y-0.5 opacity-80">
                  {archivedSessions.map((sess) =>
                    renderThreadRow(sess, false, { showProjectHint: true, compactIndent: true })
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      </div>

      {/* Bottom: single Settings entry — rarely used tools live in this secondary menu */}
      <div className="px-2 pb-2 pt-1">
        <button
          ref={settingsRef}
          type="button"
          aria-label="设置与更多"
          aria-expanded={settingsMenuOpen}
          onClick={() => setSettingsMenuOpen((v) => !v)}
          className={`flex h-9 w-full items-center gap-2.5 rounded-[10px] px-2.5 text-[13px] transition ${
            settingsMenuOpen
              ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
              : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
          }`}
        >
          <Settings className="h-[15px] w-[15px]" strokeWidth={1.65} />
          <span className="flex-1 text-left">设置</span>
          <span
            title={`网络代理：${proxyBadge.label}`}
            className="flex min-w-0 items-center gap-1.5 text-[11px] text-[var(--ink-faint)]"
          >
            <span className={`h-1.5 w-1.5 shrink-0 rounded-full ${proxyDotClass}`} />
            <span className="max-w-[96px] truncate font-mono">{proxyBadge.label}</span>
          </span>
        </button>

        <AnchoredMenu
          anchor={settingsRef.current}
          open={settingsMenuOpen}
          onClose={closeSettingsMenu}
          width={Math.max(236, Math.min(sidebarWidth - 16, 280))}
          placement="up"
          testId="settings-menu"
          ariaLabel="设置菜单"
        >
          <MenuItem
            icon={Blocks}
            label="MCP 与扩展"
            hint="官方 agy mcp / plugin / agents"
            onSelect={() => {
              setSettingsMenuOpen(false);
              setActiveModal('ecosystem');
            }}
          />
          <MenuItem
            icon={Gauge}
            label="配额与用量"
            onSelect={() => {
              setSettingsMenuOpen(false);
              setActiveModal('quota');
            }}
          />
          <MenuItem
            icon={Globe}
            label="网络代理"
            trailing={
              <>
                <span className={`h-1.5 w-1.5 rounded-full ${proxyDotClass}`} />
                <span className="max-w-[90px] truncate font-mono">{proxyBadge.label}</span>
              </>
            }
            onSelect={() => {
              setSettingsMenuOpen(false);
              setActiveModal('settings');
            }}
          />

          <MenuSeparator />
          <div className="flex items-center justify-between gap-2 px-2.5 py-1">
            <span className="text-[12px] text-[var(--ink-secondary)]">外观</span>
            <div className="flex items-center gap-0.5 rounded-lg bg-[var(--bg-surface-subtle)] p-0.5">
              {themeOptions.map((opt) => {
                const Icon = opt.icon;
                const selected = themeMode === opt.id;
                return (
                  <button
                    key={opt.id}
                    type="button"
                    aria-label={opt.aria}
                    aria-pressed={selected}
                    title={opt.label}
                    onClick={() => void setTheme(opt.id)}
                    className={`flex h-6 w-7 items-center justify-center rounded-md transition ${
                      selected
                        ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                        : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
                    }`}
                  >
                    <Icon className="h-3.5 w-3.5" strokeWidth={1.7} />
                  </button>
                );
              })}
            </div>
          </div>

          <MenuSeparator />
          <MenuItem
            icon={Command}
            label="命令面板"
            trailing={<kbd className="font-sans">Ctrl K</kbd>}
            onSelect={() => {
              setSettingsMenuOpen(false);
              setActiveModal('command-palette');
            }}
          />
          <MenuItem
            icon={Keyboard}
            label="快捷键速查表"
            trailing={<kbd className="font-sans">?</kbd>}
            onSelect={() => {
              setSettingsMenuOpen(false);
              setActiveModal('shortcuts');
            }}
          />
          <MenuItem
            icon={Settings}
            label="全部设置…"
            onSelect={() => {
              setSettingsMenuOpen(false);
              setActiveModal('settings');
            }}
          />
        </AnchoredMenu>
      </div>

      {/* Row overflow menus (thread / project) */}
      <AnchoredMenu
        anchor={rowMenu?.anchor ?? null}
        open={Boolean(menuThread)}
        onClose={closeRowMenu}
        width={204}
        align="end"
        testId="thread-actions-menu"
        ariaLabel="对话操作菜单"
      >
        {menuThread && (
          <>
            {isSessionUnread(menuThread, activityContext.unreadSessionIds) && (
              <MenuItem
                icon={CheckCheck}
                label="标记为已读"
                onSelect={() => {
                  const id = menuThread.session_id;
                  setRowMenu(null);
                  void markSessionRead(activeServerId, id, { immediate: true });
                }}
              />
            )}
            <MenuItem
              icon={menuThread.pinned ? PinOff : Pin}
              label={menuThread.pinned ? '取消置顶' : '置顶对话'}
              onSelect={() => {
                const id = menuThread.session_id;
                const nextPinned = !menuThread.pinned;
                setRowMenu(null);
                void patchSessionMeta(activeServerId, id, { pinned: nextPinned });
              }}
            />
            <MenuItem
              icon={Pencil}
              label="重命名"
              onSelect={() => {
                setRenamingId(menuThread.session_id);
                setRenameDraft(menuThread.title || '');
                setRowMenu(null);
              }}
            />
            <MenuItem
              icon={Download}
              label="导出 Markdown (.md)"
              onSelect={() => {
                const target = menuThread;
                setRowMenu(null);
                void handleExportSession(target, 'md');
              }}
            />
            <MenuItem
              icon={FileJson}
              label="导出 JSON (.json)"
              onSelect={() => {
                const target = menuThread;
                setRowMenu(null);
                void handleExportSession(target, 'json');
              }}
            />
            <MenuItem
              icon={menuThread.archived ? ArchiveRestore : Archive}
              label={menuThread.archived ? '取消归档' : '归档对话'}
              onSelect={() => {
                const id = menuThread.session_id;
                const nextArchived = !menuThread.archived;
                setRowMenu(null);
                void patchSessionMeta(activeServerId, id, { archived: nextArchived });
              }}
            />
            <MenuSeparator />
            <MenuItem
              icon={Trash2}
              label="删除对话"
              danger
              onSelect={() => {
                setPendingDelete(menuThread);
                setRowMenu(null);
              }}
            />
          </>
        )}
      </AnchoredMenu>

      <AnchoredMenu
        anchor={rowMenu?.anchor ?? null}
        open={Boolean(menuProject)}
        onClose={closeRowMenu}
        width={220}
        align="end"
        testId="project-actions-menu"
        ariaLabel="项目操作菜单"
      >
        {menuProject && (
          <>
            <MenuItem
              icon={SquarePen}
              label="在此项目中新建对话"
              onSelect={() => {
                setRowMenu(null);
                startNewDraft({ projectId: menuProject.id });
              }}
            />
            {activeServer?.isLocal && (
              <>
                <MenuSeparator />
                <MenuItem
                  icon={FolderOpen}
                  label="在资源管理器中显示"
                  onSelect={() => {
                    setRowMenu(null);
                    void tauri.openInExplorer(menuProject.path);
                  }}
                />
                <MenuItem
                  icon={Code2}
                  label="在 VS Code 中打开"
                  onSelect={() => {
                    setRowMenu(null);
                    void tauri.openInEditor(menuProject.path);
                  }}
                />
                <MenuItem
                  icon={Terminal}
                  label="在外部终端打开"
                  onSelect={() => {
                    setRowMenu(null);
                    void tauri.openInTerminal(menuProject.path);
                  }}
                />
              </>
            )}
            <MenuSeparator />
            <MenuItem
              icon={Trash2}
              label="从列表移除"
              hint="不会删除磁盘上的文件"
              danger
              onSelect={() => {
                const id = menuProject.id;
                setRowMenu(null);
                void removeProject(id);
              }}
            />
          </>
        )}
      </AnchoredMenu>

      {/* Confirmed destructive delete dialog */}
      <ConfirmDialog
        open={Boolean(pendingDelete)}
        title="确认删除此对话？"
        description="删除后该对话的历史记录将从当前节点移除，且无法恢复。工作区磁盘文件不受影响。"
        detail={pendingDelete?.title || pendingDelete?.session_id}
        confirmLabel="确认删除"
        destructive
        busy={deleting}
        onCancel={() => setPendingDelete(null)}
        onConfirm={handleConfirmDelete}
      />
    </aside>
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
      role="menuitemradio"
      aria-checked={active}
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
            {server.isLocal ? '此电脑（本地）' : server.name}
          </div>
          {!server.isLocal && (
            <div className="truncate text-[10px] text-[var(--ink-faint)]">直连 · 无代理</div>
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
