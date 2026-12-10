import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  AlertTriangle,
  GitBranch,
  GitFork,
  Loader2,
  Lock,
  MessageSquarePlus,
  Plus,
  RefreshCw,
  Trash2,
} from 'lucide-react';
import { isImeComposing, useImeComposition } from '../../lib/ime';
import { formatWorktreeSlug, normalizePathSlashes } from '../../lib/worktreePath';
import { gitBranchCacheKey, projectKey, useAppStore } from '../../state/useAppStore';
import type { ProjectSummary, WorktreeInfo } from '../../types/models';
import { isForbiddenGeminiPath } from '../../utils/pairing';
import { ModalShell } from './EcosystemModal';

const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_WORKTREES: WorktreeInfo[] = [];

export interface WorktreeModalProps {
  open: boolean;
  projectId: string;
  onClose: () => void;
}

function slugifyWorktreeName(raw: string): string {
  return raw
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9._-]+/g, '-')
    .replace(/^[-.]+/, '')
    .slice(0, 63);
}

/**
 * Client-side mirror of `fsgit.ValidateBranchRefName` (adapted from
 * generalaction/emdash `compile-worktree-git-plan.ts` @ ba9adf09, Apache-2.0).
 */
function validateBranchRef(raw: string): string | null {
  const value = raw.trim();
  if (!value) return '分支/引用名不能为空。';
  if (
    value.startsWith('-') ||
    value.endsWith('.') ||
    value.endsWith('/') ||
    value.endsWith('.lock') ||
    value.includes('@{') ||
    value.includes('..') ||
    value.includes('//') ||
    /[\x00-\x1f\x7f\s~^:?*[\\]/.test(value)
  ) {
    return `无效的 Git 引用名：${value}`;
  }
  return null;
}

export function WorktreeModal({ open, projectId, onClose }: WorktreeModalProps) {
  const activeServerId = useAppStore((s) => s.activeServerId);
  const demoMode = useAppStore((s) => s.demoMode);
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const pk = projectId ? projectKey(activeServerId, projectId) : '';
  const branchKey = projectId ? gitBranchCacheKey(activeServerId, projectId) : '';
  const worktrees = useAppStore((s) => (pk ? s.worktreesByProject[pk] : undefined)) ?? EMPTY_WORKTREES;
  const branches = useAppStore((s) => (branchKey ? s.gitBranchesByProject[branchKey]?.branches : undefined));
  const unsupported = useAppStore(
    (s) => Boolean(s.unsupportedCapabilitiesByServer[s.activeServerId]?.worktrees)
  );

  const loadWorktrees = useAppStore((s) => s.loadWorktrees);
  const createWorktree = useAppStore((s) => s.createWorktree);
  const deleteWorktree = useAppStore((s) => s.deleteWorktree);
  const startNewDraft = useAppStore((s) => s.startNewDraft);
  const pushToast = useAppStore((s) => s.pushToast);

  const [loading, setLoading] = useState(false);
  const [name, setName] = useState('');
  const [branch, setBranch] = useState('');
  const [baseRef, setBaseRef] = useState('');
  const [createBranch, setCreateBranch] = useState(true);
  const [formError, setFormError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);

  const [confirmRemovePath, setConfirmRemovePath] = useState<string | null>(null);
  const [forceRemove, setForceRemove] = useState(false);
  const [deleteBranch, setDeleteBranch] = useState(false);
  const [removingPath, setRemovingPath] = useState<string | null>(null);

  const ime = useImeComposition();
  const project = useMemo(
    () => projects.find((p) => p.id === projectId) ?? null,
    [projects, projectId]
  );

  const refresh = useCallback(async () => {
    if (!projectId) return;
    setLoading(true);
    try {
      await loadWorktrees(projectId).catch(() => []);
    } finally {
      setLoading(false);
    }
  }, [loadWorktrees, projectId]);

  useEffect(() => {
    if (!open || !projectId) return;
    setConfirmRemovePath(null);
    setForceRemove(false);
    setDeleteBranch(false);
    setFormError(null);
    void refresh();
  }, [open, projectId, activeServerId, refresh]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !isImeComposing(event)) {
        event.stopPropagation();
        onClose();
      }
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [open, onClose]);

  if (!open || !projectId) return null;

  const slugPreview = slugifyWorktreeName(name);
  const effectiveBranch = branch.trim() || (createBranch && slugPreview ? `tern/${slugPreview}` : '');

  const handleCreate = async () => {
    setFormError(null);
    const trimmedName = name.trim();
    if (!trimmedName || !slugPreview) {
      setFormError('请输入有效的 Worktree 名称（字母、数字、点、下划线或连字符）。');
      return;
    }
    if (
      slugPreview === '.' ||
      slugPreview === '..' ||
      slugPreview === '.git' ||
      isForbiddenGeminiPath(trimmedName) ||
      isForbiddenGeminiPath(slugPreview)
    ) {
      setFormError('不允许使用保留目录名（.、..、.git 或 .gemini）。');
      return;
    }
    if (!createBranch && !branch.trim()) {
      setFormError('复用现有分支时必须填写分支名。');
      return;
    }
    if (effectiveBranch) {
      const branchErr = validateBranchRef(effectiveBranch);
      if (branchErr) {
        setFormError(branchErr);
        return;
      }
    }
    if (baseRef.trim()) {
      const baseErr = validateBranchRef(baseRef);
      if (baseErr) {
        setFormError(baseErr);
        return;
      }
    }

    setCreating(true);
    try {
      const created = await createWorktree(projectId, {
        name: slugPreview,
        ...(effectiveBranch ? { branch: effectiveBranch } : {}),
        ...(createBranch && baseRef.trim() ? { base_ref: baseRef.trim() } : {}),
        create_branch: createBranch,
      });
      if (created) {
        setName('');
        setBranch('');
        setBaseRef('');
        pushToast({
          kind: 'success',
          title: `已创建 Worktree：${created.slug || slugPreview}`,
          detail: created.branch ? `分支 ${created.branch}` : undefined,
        });
      }
    } finally {
      setCreating(false);
    }
  };

  const handleRemove = async (wt: WorktreeInfo) => {
    setRemovingPath(wt.path);
    try {
      const ok = await deleteWorktree(projectId, {
        path: wt.path,
        force: forceRemove,
        deleteBranch: Boolean(wt.branch) && deleteBranch,
      });
      if (ok) {
        setConfirmRemovePath(null);
        setForceRemove(false);
        setDeleteBranch(false);
        pushToast({ kind: 'info', title: `已移除 Worktree：${wt.slug || wt.path}` });
      }
    } finally {
      setRemovingPath(null);
    }
  };

  const handleNewThread = (wt: WorktreeInfo) => {
    const label = formatWorktreeSlug(wt.path) || wt.slug || wt.branch;
    startNewDraft({
      projectId,
      worktreePath: wt.is_main ? null : wt.path,
      focusComposer: true,
    });
    pushToast({
      kind: 'info',
      title: wt.is_main
        ? `已切换到主工作区：${project?.name ?? projectId}`
        : `新对话将运行在 Worktree：${label}`,
    });
    onClose();
  };

  const handleFormEnter = (event: React.KeyboardEvent<HTMLInputElement>) => {
    if (ime.isComposing(event)) return;
    if (event.key === 'Enter') {
      event.preventDefault();
      void handleCreate();
    }
  };

  const datalistId = `worktree-refs-${projectId}`;

  return (
    <ModalShell
      title="Git Worktrees"
      subtitle={
        project
          ? `${project.name} · .worktrees/<slug> 隔离工作区`
          : '在独立 Git worktree 中并行隔离对话与改动'
      }
      onClose={onClose}
      maxWidth="max-w-xl"
      headerExtra={
        <button
          type="button"
          disabled={loading}
          onClick={() => void refresh()}
          aria-label="Refresh worktrees"
          className="inline-flex shrink-0 items-center gap-1 whitespace-nowrap rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-50"
        >
          <RefreshCw className={`h-3 w-3 shrink-0 ${loading ? 'animate-spin' : ''}`} />
          <span>刷新</span>
        </button>
      }
    >
      <div className="space-y-4">
        {unsupported ? (
          <div
            data-testid="worktrees-unsupported-banner"
            className="flex items-start gap-2.5 rounded-xl border border-[var(--warn)]/35 bg-[var(--warn-soft)] p-3.5 text-[12px] text-[var(--warn)]"
          >
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
            <div>
              <div className="font-semibold">当前服务端不支持 Git Worktrees</div>
              <p className="mt-0.5 mb-0 opacity-90">
                连接的 <code className="font-mono">agy-bridge</code> 版本较旧（未提供{' '}
                <code className="font-mono">/worktrees</code> 接口），升级后即可创建和管理隔离工作树。
              </p>
            </div>
          </div>
        ) : (
          <>
            {/* Worktree list */}
            <div className="space-y-2">
              <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
                工作树列表 ({worktrees.length})
              </div>
              {loading && worktrees.length === 0 ? (
                <div className="flex items-center justify-center gap-2 rounded-xl border border-[var(--border-subtle)] py-8 text-[12px] text-[var(--ink-muted)]">
                  <Loader2 className="h-4 w-4 animate-spin" />
                  <span>正在读取 worktrees…</span>
                </div>
              ) : worktrees.length === 0 ? (
                <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/50 px-4 py-6 text-center text-[12px] text-[var(--ink-muted)]">
                  {demoMode
                    ? 'Demo 模式下暂无模拟 Worktree，连接真实 agy-bridge 后可在此管理。'
                    : '未发现已注册的 Git worktree。'}
                </div>
              ) : (
                worktrees.map((wt) => {
                  const canBindThread = wt.is_main || wt.managed;
                  const canRemove = !demoMode && !wt.is_main && wt.managed && !wt.locked;
                  const confirming = confirmRemovePath === wt.path;
                  const removing = removingPath === wt.path;
                  const removeDisabledReason = wt.is_main
                    ? '不能移除主工作区'
                    : !wt.managed
                      ? '仅允许移除 Tern 在 .worktrees/ 下创建的工作树'
                      : wt.locked
                        ? '该 worktree 已锁定，请先解除锁定'
                        : demoMode
                          ? 'Demo 模式仅只读'
                          : undefined;

                  const derivedSlug = formatWorktreeSlug(wt.path);
                  const rowTitle = wt.is_main
                    ? project?.name || wt.slug || derivedSlug || 'main'
                    : derivedSlug || wt.slug || wt.path;
                  const pathSubtitle =
                    !wt.is_main && wt.managed && derivedSlug
                      ? `.worktrees/${derivedSlug}`
                      : normalizePathSlashes(wt.path) || wt.path;

                  return (
                    <div
                      key={wt.path}
                      data-testid={`worktree-row-${wt.slug || (wt.is_main ? 'main' : wt.path)}`}
                      className="rounded-xl border border-[var(--border-card)] bg-[var(--bg-surface-subtle)]/45 p-3"
                    >
                      <div className="flex items-start justify-between gap-2.5">
                        <div className="min-w-0 flex-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <GitFork className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                            <span
                              title={rowTitle}
                              className="truncate font-mono text-[12.5px] font-semibold text-[var(--ink-primary)]"
                            >
                              {rowTitle}
                            </span>
                            {wt.is_main && (
                              <span className="shrink-0 whitespace-nowrap rounded-full bg-[var(--accent-soft)] px-2 py-0.5 text-[10px] font-semibold text-[var(--accent-ink)]">
                                Main
                              </span>
                            )}
                            {!wt.is_main && !wt.managed && (
                              <span className="shrink-0 whitespace-nowrap rounded-full border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] text-[var(--ink-faint)]">
                                External
                              </span>
                            )}
                            {wt.locked && (
                              <span className="inline-flex shrink-0 items-center gap-0.5 whitespace-nowrap rounded-full bg-[var(--warn-soft)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--warn)]">
                                <Lock className="h-2.5 w-2.5 shrink-0" />
                                Locked
                              </span>
                            )}
                            {wt.dirty ? (
                              <span className="shrink-0 whitespace-nowrap rounded-full bg-[var(--warn-soft)] px-1.5 py-0.5 text-[10px] font-medium tabular-nums text-[var(--warn)]">
                                Dirty{wt.dirty_count > 0 ? ` (${wt.dirty_count})` : ''}
                              </span>
                            ) : (
                              <span className="shrink-0 whitespace-nowrap rounded-full bg-[var(--ok-soft)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--ok)]">
                                Clean
                              </span>
                            )}
                          </div>

                          <div className="mt-1 flex flex-wrap items-center gap-2 text-[11px] text-[var(--ink-secondary)]">
                            <span className="inline-flex min-w-0 items-center gap-1 font-mono">
                              <GitBranch className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" />
                              <span className="truncate">{wt.branch || 'detached HEAD'}</span>
                            </span>
                            {wt.head && (
                              <span className="shrink-0 whitespace-nowrap rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
                                {wt.head.slice(0, 7)}
                              </span>
                            )}
                          </div>
                        </div>

                        <div className="flex shrink-0 items-center gap-1.5">
                          <button
                            type="button"
                            disabled={!canBindThread || removing}
                            onClick={() => handleNewThread(wt)}
                            title={
                              canBindThread
                                ? '在此工作树新建草稿对话'
                                : '仅主工作区或 .worktrees/ 托管工作树可直接启动会话'
                            }
                            className="inline-flex h-7 shrink-0 items-center gap-1 whitespace-nowrap rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 text-[11.5px] font-medium text-[var(--ink-primary)] transition hover:border-[var(--accent)]/50 hover:bg-[var(--accent-soft)] hover:text-[var(--accent-ink)] disabled:cursor-not-allowed disabled:opacity-45"
                          >
                            <MessageSquarePlus className="h-3.5 w-3.5 shrink-0" />
                            <span>在此新建会话</span>
                          </button>
                          <button
                            type="button"
                            disabled={!canRemove || removing}
                            onClick={() => {
                              setConfirmRemovePath(confirming ? null : wt.path);
                              setForceRemove(false);
                              setDeleteBranch(false);
                            }}
                            title={removeDisabledReason ?? '移除此 worktree'}
                            aria-label={`Remove worktree ${wt.slug || wt.path}`}
                            className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--ink-muted)] transition hover:border-[var(--danger)]/40 hover:bg-[var(--danger-soft)] hover:text-[var(--danger)] disabled:cursor-not-allowed disabled:opacity-35"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </button>
                        </div>
                      </div>

                      <div
                        title={wt.path}
                        className="mt-1.5 w-full truncate font-mono text-[10.5px] text-[var(--ink-muted)]"
                      >
                        {pathSubtitle}
                      </div>

                      {confirming && (
                        <div className="mt-2.5 space-y-2 rounded-lg border border-[var(--danger)]/35 bg-[var(--danger-soft)] p-2.5 text-[11.5px]">
                          <div className="font-medium text-[var(--danger)]">
                            {wt.dirty
                              ? `该 worktree 仍有未提交变更${wt.dirty_count > 0 ? `（${wt.dirty_count} 项）` : ''}，移除后工作目录改动将被永久删除。`
                              : `确认移除 worktree "${wt.slug}"？关联目录将被删除。`}
                          </div>
                          <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-[11px] text-[var(--ink-primary)]">
                            <label className="inline-flex cursor-pointer items-center gap-1.5">
                              <input
                                type="checkbox"
                                checked={forceRemove}
                                onChange={(e) => setForceRemove(e.target.checked)}
                              />
                              <span>Force remove（忽略未提交变更）</span>
                            </label>
                            {wt.branch && (
                              <label className="inline-flex cursor-pointer items-center gap-1.5">
                                <input
                                  type="checkbox"
                                  checked={deleteBranch}
                                  onChange={(e) => setDeleteBranch(e.target.checked)}
                                />
                                <span>
                                  同时删除分支 <code className="font-mono">{wt.branch}</code>
                                </span>
                              </label>
                            )}
                          </div>
                          <div className="flex justify-end gap-1.5">
                            <button
                              type="button"
                              disabled={removing}
                              onClick={() => setConfirmRemovePath(null)}
                              className="shrink-0 whitespace-nowrap rounded-md bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] hover:bg-[var(--bg-surface-hover)]"
                            >
                              取消
                            </button>
                            <button
                              type="button"
                              disabled={removing || (wt.dirty && !forceRemove)}
                              onClick={() => void handleRemove(wt)}
                              className="inline-flex shrink-0 items-center gap-1 whitespace-nowrap rounded-md bg-[var(--danger)] px-2.5 py-1 text-[11px] font-medium text-white hover:opacity-90 disabled:opacity-45"
                            >
                              {removing && <Loader2 className="h-3 w-3 animate-spin" />}
                              <span>确认移除</span>
                            </button>
                          </div>
                        </div>
                      )}
                    </div>
                  );
                })
              )}
            </div>

            {/* Create worktree form */}
            <div className="space-y-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
              <div className="flex items-center justify-between gap-2">
                <span className="text-[12px] font-semibold text-[var(--ink-primary)]">
                  创建新 Worktree
                </span>
                {slugPreview && (
                  <span className="truncate font-mono text-[10.5px] text-[var(--ink-muted)]">
                    .worktrees/{slugPreview}
                  </span>
                )}
              </div>

              <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                <label className="block text-[11px] font-medium text-[var(--ink-secondary)]">
                  名称 / Slug *
                  <input
                    value={name}
                    disabled={demoMode || creating}
                    onChange={(e) => {
                      setName(e.target.value);
                      setFormError(null);
                    }}
                    onKeyDown={handleFormEnter}
                    {...ime.compositionProps}
                    placeholder="fix-auth"
                    className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[11.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none disabled:opacity-50"
                  />
                </label>

                <label className="block text-[11px] font-medium text-[var(--ink-secondary)]">
                  {createBranch ? '分支名（可选，默认 tern/<slug>）' : '已有分支名 *'}
                  <input
                    value={branch}
                    list={!createBranch && branches?.length ? datalistId : undefined}
                    disabled={demoMode || creating}
                    onChange={(e) => {
                      setBranch(e.target.value);
                      setFormError(null);
                    }}
                    onKeyDown={handleFormEnter}
                    {...ime.compositionProps}
                    placeholder={createBranch && slugPreview ? `tern/${slugPreview}` : 'tern/fix-auth'}
                    className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[11.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none disabled:opacity-50"
                  />
                </label>
              </div>

              <div className="flex flex-wrap items-end justify-between gap-2">
                <div className="min-w-[180px] flex-1 space-y-2">
                  <label className="inline-flex cursor-pointer items-center gap-1.5 text-[11.5px] text-[var(--ink-secondary)]">
                    <input
                      type="checkbox"
                      checked={createBranch}
                      disabled={demoMode || creating}
                      onChange={(e) => setCreateBranch(e.target.checked)}
                    />
                    <span>创建新分支</span>
                  </label>

                  {createBranch && (
                    <label className="block text-[11px] font-medium text-[var(--ink-secondary)]">
                      基于引用 Base ref（可选）
                      <input
                        value={baseRef}
                        list={branches?.length ? datalistId : undefined}
                        disabled={demoMode || creating}
                        onChange={(e) => {
                          setBaseRef(e.target.value);
                          setFormError(null);
                        }}
                        onKeyDown={handleFormEnter}
                        {...ime.compositionProps}
                        placeholder="HEAD"
                        className="mt-1 w-full rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-1.5 font-mono text-[11.5px] text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none disabled:opacity-50"
                      />
                    </label>
                  )}
                </div>

                <button
                  type="button"
                  disabled={demoMode || creating || !slugPreview}
                  onClick={() => void handleCreate()}
                  className="inline-flex h-8 shrink-0 items-center gap-1.5 whitespace-nowrap rounded-lg bg-[var(--ink-primary)] px-3.5 text-[12px] font-medium text-[var(--bg-surface)] transition hover:opacity-90 disabled:cursor-not-allowed disabled:bg-[var(--bg-surface-active)] disabled:text-[var(--ink-secondary)] disabled:opacity-100 disabled:ring-1 disabled:ring-[var(--border-strong)]"
                >
                  {creating ? (
                    <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin" />
                  ) : (
                    <Plus className="h-3.5 w-3.5 shrink-0" />
                  )}
                  <span>创建 Worktree</span>
                </button>
              </div>

              {branches && branches.length > 0 && (
                <datalist id={datalistId}>
                  {branches.map((b) => (
                    <option key={b.name} value={b.name} />
                  ))}
                </datalist>
              )}

              {formError && (
                <div className="rounded-lg border border-[var(--danger)]/35 bg-[var(--danger-soft)] px-2.5 py-1.5 text-[11.5px] text-[var(--danger)]">
                  {formError}
                </div>
              )}
            </div>
          </>
        )}
      </div>
    </ModalShell>
  );
}
