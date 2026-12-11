import { useEffect, useMemo, useRef, useState } from 'react';
import { Check, ChevronDown, GitBranch, Loader2, Plus, Search, X } from 'lucide-react';
import { fuzzyMatch } from '../lib/fuzzy';
import { isImeComposing, useImeComposition } from '../lib/ime';
import { formatWorktreeSlug, resolveEffectiveWorktreePath } from '../lib/worktreePath';
import {
  computeLocalBranches,
  gitBranchCacheKey,
  PROJECT_FILTER_ALL,
  PROJECT_FILTER_NONE,
  sessionKey,
  useAppStore,
} from '../state/useAppStore';
import type { ProjectSummary, SessionSummary } from '../types/models';

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];

export function BranchSwitcher({ placement = 'down' }: { placement?: 'up' | 'down' }) {
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const storedBranches = useAppStore((s) => (key ? s.branchesBySession[key] : undefined));
  const selectSession = useAppStore((s) => s.selectSession);
  const forkSession = useAppStore((s) => s.forkSession);

  const [open, setOpen] = useState(false);
  const containerRef = useRef<HTMLDivElement>(null);

  const activeSession = useMemo(
    () => sessions.find((s) => s.session_id === activeSessionId) ?? null,
    [sessions, activeSessionId]
  );

  const branches = useMemo(() => {
    if (!activeSessionId) return [];
    if (storedBranches && storedBranches.length > 0) return storedBranches;
    return computeLocalBranches(sessions, activeSessionId);
  }, [storedBranches, sessions, activeSessionId]);

  useEffect(() => {
    if (!open) return;
    const onDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (isImeComposing(e)) return;
      if (e.key === 'Escape') {
        e.stopPropagation();
        setOpen(false);
      }
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  if (!activeSession || (branches.length <= 1 && !activeSession.parent_session_id)) {
    return null;
  }

  return (
    <div className="relative" ref={containerRef}>
      <button
        type="button"
        data-testid="branch-switcher-trigger"
        aria-label="切换对话分支"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
        className="inline-flex items-center gap-1 rounded-full bg-[var(--bg-surface)] px-2.5 py-0.5 text-[11.5px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
      >
        <GitBranch className="h-3 w-3 text-[var(--accent)]" strokeWidth={1.8} />
        <span>分支 ({Math.max(branches.length, 1)})</span>
        <ChevronDown className="h-3 w-3 opacity-60" />
      </button>

      {open && (
        <div
          data-testid="branch-switcher-popover"
          className={`absolute left-0 z-50 w-[280px] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)] ${
            placement === 'up' ? 'bottom-full mb-2' : 'top-full mt-2'
          }`}
        >
          <div className="flex items-center justify-between px-2.5 py-1">
            <span className="text-[11px] font-medium text-[var(--ink-faint)]">对话分支树</span>
            <span className="text-[10.5px] text-[var(--ink-faint)]">{branches.length} 个分支</span>
          </div>

          <div className="max-h-56 space-y-0.5 overflow-y-auto">
            {branches.map((br) => {
              const isCurrent = br.session_id === activeSessionId;
              const isRoot = !br.parent_session_id;
              return (
                <button
                  key={br.session_id}
                  type="button"
                  onClick={() => {
                    setOpen(false);
                    if (!isCurrent) {
                      void selectSession(activeServerId, br.session_id);
                    }
                  }}
                  className={`flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition ${
                    isCurrent
                      ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                      : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                  }`}
                >
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-1.5">
                      <GitBranch className="h-3 w-3 shrink-0 text-[var(--ink-muted)]" />
                      <span className="truncate text-[12.5px] font-medium">
                        {br.branch_label || (isRoot ? '主线' : br.title || br.session_id.slice(0, 8))}
                      </span>
                      {br.branch_from_seq ? (
                        <span className="shrink-0 rounded bg-[var(--bg-surface-subtle)] px-1 font-mono text-[9.5px] text-[var(--ink-faint)]">
                          #{br.branch_from_seq}
                        </span>
                      ) : null}
                    </div>
                    <div className="mt-0.5 truncate text-[11px] text-[var(--ink-faint)]">
                      {br.title || br.session_id}
                    </div>
                  </div>
                  {isCurrent && <Check className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />}
                </button>
              );
            })}
          </div>

          <div className="my-1.5 border-t border-[var(--border-subtle)]" />

          <button
            type="button"
            onClick={() => {
              setOpen(false);
              void forkSession();
            }}
            className="flex w-full items-center gap-1.5 rounded-xl px-2.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Plus className="h-3.5 w-3.5" />
            <span>从当前位置新建分支</span>
          </button>
        </div>
      )}
    </div>
  );
}

/**
 * Compact Git branch switcher popover rendered in `Titlebar.tsx`.
 * Backed by `loadGitBranches` / `gitCheckout`, degrading cleanly to a static badge
 * when connected to an older bridge returning `unsupported: true`.
 */
export function GitBranchSwitcher() {
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftWorktreePath = useAppStore((s) => s.draftWorktreePath);
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const gitBranchesByProject = useAppStore((s) => s.gitBranchesByProject);
  const unsupportedCaps = useAppStore((s) => s.unsupportedCapabilitiesByServer[s.activeServerId]);
  const loadGitBranches = useAppStore((s) => s.loadGitBranches);
  const gitCheckout = useAppStore((s) => s.gitCheckout);

  const [open, setOpen] = useState(false);
  const [filterQuery, setFilterQuery] = useState('');
  const [newBranchName, setNewBranchName] = useState('');
  const [loading, setLoading] = useState(false);
  const [switching, setSwitching] = useState(false);
  const [branchError, setBranchError] = useState<string | null>(null);

  const containerRef = useRef<HTMLDivElement>(null);
  const filterInputRef = useRef<HTMLInputElement>(null);
  const filterIme = useImeComposition();
  const createIme = useImeComposition();

  const activeSession = useMemo(
    () => sessions.find((s) => s.session_id === activeSessionId) ?? null,
    [sessions, activeSessionId]
  );

  const activeProject = useMemo(() => {
    if (activeSession?.project_id) {
      return projects.find((p) => p.id === activeSession.project_id) ?? null;
    }
    if (!activeSessionId && draftProjectId && draftProjectId !== PROJECT_FILTER_NONE) {
      return projects.find((p) => p.id === draftProjectId) ?? null;
    }
    if (
      selectedProjectFilter &&
      selectedProjectFilter !== PROJECT_FILTER_ALL &&
      selectedProjectFilter !== PROJECT_FILTER_NONE
    ) {
      return projects.find((p) => p.id === selectedProjectFilter) ?? null;
    }
    return projects[0] ?? null;
  }, [activeSession, activeSessionId, draftProjectId, selectedProjectFilter, projects]);

  const worktreePath = resolveEffectiveWorktreePath({
    session: activeSession,
    projectRoot: activeProject?.path,
    draftWorktreePath: !activeSessionId ? draftWorktreePath : null,
  });
  const worktreeLabel = formatWorktreeSlug(worktreePath, { stripWorktreePrefix: true });

  const pk = activeProject
    ? gitBranchCacheKey(activeServerId, activeProject.id, worktreePath)
    : '';
  const branchData = pk ? gitBranchesByProject[pk] : undefined;
  const isUnsupported = Boolean(branchData?.unsupported || unsupportedCaps?.gitBranches);
  const currentBranch = branchData?.current || activeProject?.git_branch || '';

  useEffect(() => {
    if (!open || !activeProject) return;
    setBranchError(null);
    setLoading(true);
    void loadGitBranches(activeProject.id, worktreePath ? { worktreePath } : undefined)
      .catch(() => {})
      .finally(() => {
        setLoading(false);
      });
    const rafId = requestAnimationFrame(() => filterInputRef.current?.focus());
    return () => cancelAnimationFrame(rafId);
  }, [open, activeProject?.id, worktreePath, loadGitBranches]);

  useEffect(() => {
    if (!open) return;
    const onDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (isImeComposing(e)) return;
      if (e.key === 'Escape') {
        e.stopPropagation();
        setOpen(false);
      }
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  const filteredBranches = useMemo(() => {
    const list = branchData?.branches ?? [];
    const q = filterQuery.trim();
    if (!q) return list;
    return list.filter(
      (b) => Boolean(fuzzyMatch(q, b.name)) || Boolean(b.upstream && fuzzyMatch(q, b.upstream))
    );
  }, [branchData, filterQuery]);

  if (!activeProject || !currentBranch) {
    return null;
  }

  const handleCheckout = async (branch: string, create = false) => {
    const trimmed = branch.trim();
    if (!trimmed) return;
    if (trimmed.startsWith('-') || /\s|\.\./.test(trimmed)) {
      setBranchError('分支名无效（不能以 - 开头或包含空格/..）');
      return;
    }
    setBranchError(null);
    setSwitching(true);
    try {
      const ok = await gitCheckout(
        {
          branch: trimmed,
          create,
          ...(worktreePath ? { worktree_path: worktreePath } : {}),
        },
        activeProject.id
      );
      if (ok) {
        setNewBranchName('');
        setFilterQuery('');
        setOpen(false);
      }
    } finally {
      setSwitching(false);
    }
  };

  // Degrade cleanly to a quiet static branch label on older bridges without git/branches support.
  if (isUnsupported && !open) {
    return (
      <span
        data-testid="git-branch-static"
        title={`${activeProject.name} · ${currentBranch}（当前 Bridge 版本仅支持只读显示）`}
        className="inline-flex h-6 max-w-[150px] items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)]/75 px-2 font-mono text-[11px] text-[var(--ink-muted)]"
      >
        <GitBranch className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" strokeWidth={1.75} />
        <span className="truncate">{currentBranch}</span>
      </span>
    );
  }

  return (
    <div className="relative" ref={containerRef} data-no-drag>
      <button
        type="button"
        data-testid="git-branch-switcher-trigger"
        aria-label="切换 Git 分支"
        aria-expanded={open}
        title={`${activeProject.name}${worktreeLabel ? ` (${worktreeLabel})` : ''} · 分支 ${currentBranch}`}
        onClick={() => setOpen((v) => !v)}
        className="inline-flex h-6 max-w-[170px] items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)]/80 px-2 font-mono text-[11px] text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
      >
        <GitBranch className="h-3 w-3 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
        <span className="truncate">{currentBranch}</span>
        {activeProject.dirty_count > 0 && (
          <span
            title={`${activeProject.dirty_count} 个未提交变更`}
            className="h-1.5 w-1.5 shrink-0 rounded-full bg-[var(--warn)]"
          />
        )}
        <ChevronDown className="h-3 w-3 shrink-0 opacity-55" />
      </button>

      {open && (
        <div
          data-testid="git-branch-switcher-popover"
          className="absolute left-0 top-full z-50 mt-1.5 w-[290px] overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)]"
        >
          <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-3 py-2">
            <div className="min-w-0">
              <div className="truncate text-[12px] font-semibold text-[var(--ink-primary)]">
                {activeProject.name}
              </div>
              <div className="truncate font-mono text-[10.5px] text-[var(--ink-faint)]">
                {worktreeLabel ? `Worktree：${worktreeLabel}` : currentBranch}
              </div>
            </div>
            {loading && <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--ink-faint)]" />}
          </div>

          {isUnsupported ? (
            <div className="px-3.5 py-4 text-[12px] leading-relaxed text-[var(--ink-muted)]">
              当前 Bridge 版本暂不支持切换分支，仅显示当前分支{' '}
              <code className="rounded bg-[var(--bg-surface-subtle)] px-1 py-0.5 font-mono text-[11px] text-[var(--ink-primary)]">
                {currentBranch}
              </code>
              。
            </div>
          ) : (
            <>
              {/* Filter Input */}
              <div className="flex items-center gap-1.5 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/55 px-2.5 py-1.5">
                <Search className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
                <input
                  ref={filterInputRef}
                  type="text"
                  aria-label="筛选 Git 分支"
                  value={filterQuery}
                  onChange={(e) => setFilterQuery(e.target.value)}
                  {...filterIme.compositionProps}
                  onKeyDown={(e) => {
                    if (filterIme.isComposing(e)) return;
                    if (e.key === 'Escape') {
                      e.stopPropagation();
                      setOpen(false);
                    }
                  }}
                  placeholder="筛选本地分支…"
                  className="flex-1 bg-transparent text-[12px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none"
                />
                {filterQuery && (
                  <button
                    type="button"
                    aria-label="清除分支筛选"
                    onClick={() => setFilterQuery('')}
                    className="rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
                  >
                    <X className="h-3 w-3" />
                  </button>
                )}
              </div>

              {/* Branch List */}
              <div className="max-h-52 overflow-y-auto p-1.5">
                {filteredBranches.length === 0 ? (
                  <div className="py-4 text-center text-[11.5px] text-[var(--ink-faint)]">
                    {loading ? '正在读取本地分支…' : '没有匹配的本地分支'}
                  </div>
                ) : (
                  filteredBranches.map((br) => (
                    <button
                      key={br.name}
                      type="button"
                      disabled={switching}
                      onClick={() => {
                        if (br.current) {
                          setOpen(false);
                          return;
                        }
                        void handleCheckout(br.name, false);
                      }}
                      className={`flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-1.5 text-left transition ${
                        br.current
                          ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                      } disabled:opacity-50`}
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-1.5">
                          <GitBranch className="h-3 w-3 shrink-0 text-[var(--ink-muted)]" />
                          <span className="truncate font-mono text-[12px] font-medium">
                            {br.name}
                          </span>
                        </div>
                        {br.upstream && (
                          <div className="truncate pl-[18px] font-mono text-[10px] text-[var(--ink-faint)]">
                            {br.upstream}
                          </div>
                        )}
                      </div>
                      <div className="flex shrink-0 items-center gap-1.5">
                        {br.short_hash && (
                          <span className="font-mono text-[10px] text-[var(--ink-faint)]">
                            {br.short_hash}
                          </span>
                        )}
                        {br.current && <Check className="h-3.5 w-3.5 text-[var(--accent)]" />}
                      </div>
                    </button>
                  ))
                )}
              </div>

              {/* Inline Create Branch */}
              <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/55 p-2">
                <div className="flex items-center gap-1.5">
                  <input
                    type="text"
                    aria-label="新建 Git 分支名"
                    value={newBranchName}
                    onChange={(e) => {
                      setNewBranchName(e.target.value);
                      if (branchError) setBranchError(null);
                    }}
                    {...createIme.compositionProps}
                    onKeyDown={(e) => {
                      if (createIme.isComposing(e)) return;
                      if (e.key === 'Enter' && newBranchName.trim()) {
                        e.preventDefault();
                        void handleCheckout(newBranchName, true);
                      } else if (e.key === 'Escape') {
                        e.stopPropagation();
                        setOpen(false);
                      }
                    }}
                    placeholder="新建分支名 (如 feat/ui)…"
                    className="h-7 min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 font-mono text-[11.5px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:outline-none"
                  />
                  <button
                    type="button"
                    disabled={switching || !newBranchName.trim()}
                    onClick={() => void handleCheckout(newBranchName, true)}
                    className="inline-flex h-7 shrink-0 items-center gap-1 rounded-lg bg-[var(--ink-primary)] px-2.5 text-[11.5px] font-medium text-[var(--bg-surface)] transition hover:opacity-90 disabled:opacity-40"
                  >
                    <Plus className="h-3 w-3" />
                    <span>创建</span>
                  </button>
                </div>
                {branchError && (
                  <div className="mt-1 px-0.5 text-[10.5px] text-[var(--danger)]">{branchError}</div>
                )}
              </div>
            </>
          )}
        </div>
      )}
    </div>
  );
}
