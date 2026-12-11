/**
 * Sidebar thread activity priority ranking, sorting, and WeakMap-cached fuzzy search.
 * Adapted from stablyai/orca `agent-list-status.ts` / `activity-thread-grouping.ts` (MIT)
 * and pingdotgg/t3code `Sidebar.logic.ts` (MIT).
 */

import type { ProjectSummary, SessionSummary } from '../types/models';
import { fuzzyMatch } from './fuzzy';

export type ThreadActivityKind = 'approval' | 'failed' | 'running' | 'unread' | 'idle';

export type SidebarSortMode = 'recent' | 'activity';

export const SIDEBAR_SORT_STORAGE_KEY = 'tern:sidebar-sort:v1';
export const MAX_SIDEBAR_SEARCH_BYTES = 2048;

export const THREAD_ACTIVITY_RANK: Readonly<Record<ThreadActivityKind, number>> = {
  approval: 0,
  failed: 1,
  running: 2,
  unread: 3,
  idle: 4,
};

export interface ThreadActivityStyle {
  show: boolean;
  dotClass: string;
  label: string;
  labelZh: string;
}

const ACTIVITY_STYLES: Readonly<Record<ThreadActivityKind, ThreadActivityStyle>> = {
  approval: {
    show: true,
    dotClass: 'agy-pulse bg-[var(--warn)]',
    label: 'Waiting approval',
    labelZh: '等待审批',
  },
  failed: {
    show: true,
    dotClass: 'bg-[var(--danger)]',
    label: 'Failed',
    labelZh: '执行失败',
  },
  running: {
    show: true,
    dotClass: 'agy-pulse bg-[var(--accent)]',
    label: 'Running',
    labelZh: '运行中',
  },
  unread: {
    show: true,
    dotClass: 'bg-[var(--ok)]',
    label: 'Unread update',
    labelZh: '未读更新',
  },
  idle: {
    show: false,
    dotClass: '',
    label: 'Idle',
    labelZh: '空闲',
  },
};

export interface ThreadActivityContext {
  pendingPermissionSessionIds?: ReadonlySet<string>;
  parkedSessionIds?: ReadonlySet<string>;
  unreadSessionIds?: ReadonlySet<string>;
}

export function isSessionUnread(
  session: SessionSummary,
  unreadSessionIds?: ReadonlySet<string>
): boolean {
  if (unreadSessionIds?.has(session.session_id)) {
    return true;
  }
  if (session.has_unread === true) {
    return true;
  }
  if (session.has_unread === false) {
    return false;
  }
  if (
    typeof session.latest_seq === 'number' &&
    typeof session.last_read_seq === 'number' &&
    session.latest_seq > session.last_read_seq &&
    session.attention_state === 'unread_done'
  ) {
    return true;
  }
  return session.attention_state === 'unread_done';
}

export function resolveThreadActivity(
  session: SessionSummary,
  ctx: ThreadActivityContext = {}
): ThreadActivityKind {
  const isParked = Boolean(
    session.parked_waiting_subagents || ctx.parkedSessionIds?.has(session.session_id)
  );
  if (
    ctx.pendingPermissionSessionIds?.has(session.session_id) ||
    (session.pending_permission_count ?? 0) > 0 ||
    (!isParked &&
      (session.status === 'waiting_permission' ||
        session.attention_state === 'permission_pending'))
  ) {
    return 'approval';
  }
  if (!isParked && (session.status === 'error' || session.attention_state === 'error')) {
    return 'failed';
  }
  if (!isParked && (session.status === 'running' || session.attention_state === 'running')) {
    return 'running';
  }
  if (isSessionUnread(session, ctx.unreadSessionIds)) {
    return 'unread';
  }
  return 'idle';
}

export function getThreadActivityStyle(kind: ThreadActivityKind): ThreadActivityStyle {
  return ACTIVITY_STYLES[kind];
}

function sessionTimestamp(session: SessionSummary): string {
  return session.updated_at || session.created_at || '';
}

export function compareSessions(
  a: SessionSummary,
  b: SessionSummary,
  mode: SidebarSortMode,
  ctx: ThreadActivityContext = {}
): number {
  const aPinned = Boolean(a.pinned);
  const bPinned = Boolean(b.pinned);
  if (aPinned !== bPinned) {
    return aPinned ? -1 : 1;
  }
  if (aPinned && bPinned) {
    const pinDiff = (b.pinned_at || '').localeCompare(a.pinned_at || '');
    if (pinDiff !== 0) return pinDiff;
  }

  if (mode === 'activity') {
    const rankA = THREAD_ACTIVITY_RANK[resolveThreadActivity(a, ctx)];
    const rankB = THREAD_ACTIVITY_RANK[resolveThreadActivity(b, ctx)];
    if (rankA !== rankB) {
      return rankA - rankB;
    }
  }

  return sessionTimestamp(b).localeCompare(sessionTimestamp(a));
}

/**
 * Sorts a group of sessions according to `mode` while keeping forked child branches
 * indented directly underneath their parent session when present in the same group.
 */
export function orderSessionsWithBranches(
  list: readonly SessionSummary[],
  mode: SidebarSortMode,
  ctx: ThreadActivityContext = {}
): SessionSummary[] {
  const sorted = [...list].sort((a, b) => compareSessions(a, b, mode, ctx));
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
}

export function extractWorktreeLabel(worktreePath?: string): string {
  if (!worktreePath) return '';
  const cleaned = worktreePath.replace(/[\\/]+$/, '');
  if (!cleaned) return '';
  const parts = cleaned.split(/[\\/]/).filter(Boolean);
  return parts[parts.length - 1] ?? '';
}

interface SearchCacheEntry {
  key: string;
  fields: string[];
}

const searchFieldCache = new WeakMap<SessionSummary, SearchCacheEntry>();

function getSearchFields(session: SessionSummary, project?: ProjectSummary): string[] {
  const projKey = project ? `${project.name}\0${project.git_branch}` : '';
  const cacheKey = `${session.title}\0${session.cwd}\0${session.branch_label ?? ''}\0${session.worktree_path ?? ''}\0${projKey}`;
  const cached = searchFieldCache.get(session);
  if (cached && cached.key === cacheKey) {
    return cached.fields;
  }
  const fields = [
    session.title,
    session.session_id,
    session.cwd,
    session.branch_label ?? '',
    extractWorktreeLabel(session.worktree_path),
    session.worktree_path ?? '',
    project?.name ?? '',
    project?.git_branch ?? '',
  ].filter(Boolean);

  searchFieldCache.set(session, { key: cacheKey, fields });
  return fields;
}

/**
 * Fuzzy-matches a session against a sidebar search query across title, project name,
 * git branch, worktree slug, branch label, and cwd (query capped at 2048 chars).
 */
export function matchesThreadSearch(
  session: SessionSummary,
  rawQuery: string,
  project?: ProjectSummary
): boolean {
  const q = rawQuery.trim().slice(0, MAX_SIDEBAR_SEARCH_BYTES);
  if (!q) return true;
  const fields = getSearchFields(session, project);
  for (const field of fields) {
    if (fuzzyMatch(q, field)) return true;
  }
  return false;
}

export function loadSidebarSortMode(): SidebarSortMode {
  if (typeof window === 'undefined' || !window.localStorage) return 'recent';
  try {
    const raw = window.localStorage.getItem(SIDEBAR_SORT_STORAGE_KEY);
    return raw === 'activity' ? 'activity' : 'recent';
  } catch {
    return 'recent';
  }
}

export function saveSidebarSortMode(mode: SidebarSortMode): void {
  if (typeof window === 'undefined' || !window.localStorage) return;
  try {
    window.localStorage.setItem(SIDEBAR_SORT_STORAGE_KEY, mode);
  } catch {
    // ignore storage quota errors
  }
}
