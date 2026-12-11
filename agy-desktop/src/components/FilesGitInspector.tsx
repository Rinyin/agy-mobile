import { useCallback, useEffect, useMemo, useRef, useState, type MouseEvent } from 'react';
import {
  AlertTriangle,
  ArrowLeft,
  AtSign,
  Check,
  ChevronDown,
  ChevronRight,
  Code2,
  Columns2,
  Copy,
  FileCode2,
  Folder,
  FolderOpen,
  GitBranch,
  GitCommitHorizontal,
  GitFork,
  Loader2,
  Minus,
  Plus,
  RefreshCw,
  Rows2,
  Search,
  Terminal,
  Undo2,
  WrapText,
  X,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import {
  groupGitStatusByBucket,
  type ChangeBucket,
  type FileTreeNode,
} from '../lib/fileTreeBuilder';
import { rankFuzzy } from '../lib/fuzzy';
import { useImeComposition } from '../lib/ime';
import { isMacPlatform } from '../lib/keybindings';
import {
  formatWorktreeSlug,
  normalizePathSlashes,
  resolveEffectiveWorktreePath,
} from '../lib/worktreePath';
import {
  PROJECT_FILTER_NONE,
  gitBranchCacheKey,
  useAppStore,
} from '../state/useAppStore';
import type { ProjectSummary, SessionSummary } from '../types/models';
import { parseUnifiedDiff } from '../utils/diffParser';
import { formatRelativeTime } from '../utils/format';
import { detectLanguageFromPath } from '../utils/syntax';
import {
  DiffFileViewer,
  SPLIT_DIFF_MIN_WIDTH_PX,
  SyntaxLine,
  formatLineReference,
  statusBadgeClass,
  type DiffLineRange,
  type DiffViewMode,
} from './DiffFileViewer';

const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_SESSIONS: SessionSummary[] = [];

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n);
}

/**
 * Formats an ISO-8601 git timestamp as a concise relative string (`刚刚` / `12m ago` /
 * `2h ago` / `3d ago`) or compact calendar date for older commits, preserving already
 * pre-formatted labels verbatim.
 */
export function formatCommitTimestamp(raw: string): string {
  const trimmed = (raw || '').trim();
  if (!trimmed || trimmed.startsWith('0001-')) return '';
  const ts = Date.parse(trimmed);
  if (Number.isNaN(ts)) return trimmed;
  const diffSec = Math.floor((Date.now() - ts) / 1000);
  if (diffSec < 7 * 86400) {
    const rel = formatRelativeTime(trimmed);
    return rel === 'just now' ? '刚刚' : rel || trimmed;
  }
  const dt = new Date(ts);
  const nowYear = new Date().getFullYear();
  if (dt.getFullYear() !== nowYear) {
    return `${dt.getFullYear()}-${pad2(dt.getMonth() + 1)}-${pad2(dt.getDate())}`;
  }
  return `${pad2(dt.getMonth() + 1)}-${pad2(dt.getDate())} ${pad2(dt.getHours())}:${pad2(dt.getMinutes())}`;
}

export interface FilesGitInspectorProps {
  onOpenWorktrees: (projectId: string) => void;
}

export function FilesGitInspector({ onOpenWorktrees }: FilesGitInspectorProps) {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const demoMode = useAppStore((s) => s.demoMode);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftWorktreePath = useAppStore((s) => s.draftWorktreePath);
  const subTab = useAppStore((s) => s.rightPaneFilesSubTab);
  const setSubTab = useAppStore((s) => s.setRightPaneFilesSubTab);
  const fileTreeByPath = useAppStore((s) => s.fileTreeByPath);
  const currentTreePath = useAppStore((s) => s.currentTreePath);
  const selectedFile = useAppStore((s) => s.selectedFile);
  const selectedFileHighlight = useAppStore((s) => s.selectedFileHighlight);
  const selectedFileFocusNonce = useAppStore((s) => s.selectedFileFocusNonce);
  const gitStatus = useAppStore((s) => s.gitStatus);
  const gitLog = useAppStore((s) => s.gitLog);
  const selectedCommitDiff = useAppStore((s) => s.selectedCommitDiff);
  const unsupportedCaps = useAppStore((s) => s.unsupportedCapabilitiesByServer[s.activeServerId]);

  const loadTreePath = useAppStore((s) => s.loadTreePath);
  const ensureWorkspaceFileIndex = useAppStore((s) => s.ensureWorkspaceFileIndex);
  const openProjectFile = useAppStore((s) => s.openProjectFile);
  const insertComposerReference = useAppStore((s) => s.insertComposerReference);
  const pushToast = useAppStore((s) => s.pushToast);
  const openFileInDiffStore = useAppStore((s) => s.openFileInDiff);
  const loadCommitDiff = useAppStore((s) => s.loadCommitDiff);
  const clearCommitDiff = useAppStore((s) => s.clearCommitDiff);
  const loadGitBranches = useAppStore((s) => s.loadGitBranches);
  const gitCheckout = useAppStore((s) => s.gitCheckout);
  const gitStage = useAppStore((s) => s.gitStage);
  const gitUnstage = useAppStore((s) => s.gitUnstage);
  const gitDiscard = useAppStore((s) => s.gitDiscard);
  const gitCommit = useAppStore((s) => s.gitCommit);

  const [entryFilter, setEntryFilter] = useState('');
  const [copiedFilePath, setCopiedFilePath] = useState(false);
  const [previewAnchorLine, setPreviewAnchorLine] = useState<number | null>(null);
  const [previewSelectedRange, setPreviewSelectedRange] = useState<DiffLineRange | null>(null);

  const [commitMessage, setCommitMessage] = useState('');
  const [committing, setCommitting] = useState(false);
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const [confirmDiscardPath, setConfirmDiscardPath] = useState<string | null>(null);
  const [branchMenuOpen, setBranchMenuOpen] = useState(false);
  const [collapsedDirs, setCollapsedDirs] = useState<ReadonlySet<string>>(() => new Set());
  const [collapsedBuckets, setCollapsedBuckets] = useState<ReadonlySet<ChangeBucket>>(() => new Set());

  const [commitDiffMode, setCommitDiffMode] = useState<DiffViewMode>('unified');
  const [commitDiffWrap, setCommitDiffWrap] = useState(false);
  const [refreshingFiles, setRefreshingFiles] = useState(false);
  const [copiedCommitHash, setCopiedCommitHash] = useState(false);
  const [showCommitStat, setShowCommitStat] = useState(false);

  const previewContainerRef = useRef<HTMLDivElement>(null);
  const [commitScrollRoot, setCommitScrollRoot] = useState<HTMLDivElement | null>(null);
  const [commitViewportWidth, setCommitViewportWidth] = useState<number | null>(null);
  const lastFocusNonceRef = useRef(selectedFileFocusNonce);
  const branchFetchKeyRef = useRef<string | null>(null);
  const copyFileTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const copyHashTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const filterIme = useImeComposition();
  const commitIme = useImeComposition();

  useEffect(() => {
    return () => {
      if (copyFileTimerRef.current !== null) clearTimeout(copyFileTimerRef.current);
      if (copyHashTimerRef.current !== null) clearTimeout(copyHashTimerRef.current);
    };
  }, []);

  useEffect(() => {
    if (!commitScrollRoot) {
      setCommitViewportWidth(null);
      return;
    }
    const updateWidth = (raw: number) => {
      if (raw > 0) setCommitViewportWidth((prev) => (prev === Math.round(raw) ? prev : Math.round(raw)));
    };
    updateWidth(commitScrollRoot.getBoundingClientRect().width);
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver((entries) => {
      for (const entry of entries) {
        updateWidth(entry.contentRect.width);
      }
    });
    observer.observe(commitScrollRoot);
    return () => observer.disconnect();
  }, [commitScrollRoot]);

  useEffect(() => {
    if (selectedFileFocusNonce !== lastFocusNonceRef.current) {
      lastFocusNonceRef.current = selectedFileFocusNonce;
      setSubTab('files');
    }
  }, [selectedFileFocusNonce, setSubTab]);

  useEffect(() => {
    setPreviewAnchorLine(null);
    setPreviewSelectedRange(null);
  }, [selectedFile?.project_id, selectedFile?.path]);

  useEffect(() => {
    setEntryFilter('');
  }, [currentTreePath]);

  const activeServer = servers.find((s) => s.id === activeServerId);
  const activeSession = sessions.find((s) => s.session_id === activeSessionId) ?? null;
  const activeProject = useMemo(() => {
    if (activeSession?.project_id) {
      return projects.find((p) => p.id === activeSession.project_id) ?? null;
    }
    if (!activeSession) {
      if (draftProjectId === PROJECT_FILTER_NONE) return null;
      const draftMatch = projects.find((p) => p.id === draftProjectId);
      if (draftMatch) return draftMatch;
    }
    return projects.find((p) => p.id === selectedProjectFilter) ?? projects[0] ?? null;
  }, [activeSession, draftProjectId, projects, selectedProjectFilter]);

  const effectiveWorktreePath = useMemo(
    () =>
      resolveEffectiveWorktreePath({
        session: activeSession,
        projectRoot: activeProject?.path,
        draftWorktreePath,
      }) ?? '',
    [activeSession, activeProject?.path, draftWorktreePath]
  );
  const worktreeSlug = useMemo(
    () => (effectiveWorktreePath ? formatWorktreeSlug(effectiveWorktreePath) : ''),
    [effectiveWorktreePath]
  );
  const branchCacheKey = activeProject
    ? gitBranchCacheKey(activeServerId, activeProject.id, effectiveWorktreePath || undefined)
    : '';
  const branchesRes = useAppStore((s) =>
    branchCacheKey ? s.gitBranchesByProject[branchCacheKey] : undefined
  );
  const gitWritesUnsupported = Boolean(unsupportedCaps?.gitBranches || branchesRes?.unsupported);
  const worktreesUnsupported = Boolean(unsupportedCaps?.worktrees);
  const normalizedWorktreeKey = normalizePathSlashes(effectiveWorktreePath).toLowerCase();

  useEffect(() => {
    setConfirmDiscardPath(null);
    setBranchMenuOpen(false);
  }, [activeProject?.id, activeServerId, normalizedWorktreeKey]);

  useEffect(() => {
    if (subTab !== 'git' || demoMode || !activeProject || gitWritesUnsupported) return;
    const key = `${activeServerId}::${activeProject.id}::${normalizedWorktreeKey}`;
    if (branchFetchKeyRef.current === key) return;
    branchFetchKeyRef.current = key;
    void loadGitBranches(
      activeProject.id,
      effectiveWorktreePath ? { worktreePath: effectiveWorktreePath } : undefined
    ).catch(() => null);
  }, [
    subTab,
    demoMode,
    activeServerId,
    activeProject,
    effectiveWorktreePath,
    normalizedWorktreeKey,
    gitWritesUnsupported,
    loadGitBranches,
  ]);

  const selectedFileLines = useMemo(
    () => (selectedFile && !selectedFile.is_binary ? selectedFile.content.replace(/\r\n/g, '\n').split('\n') : []),
    [selectedFile]
  );

  useEffect(() => {
    if (subTab !== 'files' || !selectedFile || selectedFile.is_binary) return;
    const container = previewContainerRef.current;
    if (!container) return;
    if (selectedFileHighlight) {
      const totalLines = Math.max(1, selectedFileLines.length);
      const targetLine = Math.min(Math.max(1, selectedFileHighlight.startLine), totalLines);
      const lineEl = container.querySelector<HTMLElement>(`[data-line-number="${targetLine}"]`);
      lineEl?.scrollIntoView?.({ block: 'center', behavior: 'smooth' });
    } else if (selectedFileFocusNonce > 0) {
      container.scrollTop = 0;
    }
  }, [
    subTab,
    selectedFile?.project_id,
    selectedFile?.path,
    selectedFile?.is_binary,
    selectedFileLines.length,
    selectedFileHighlight?.startLine,
    selectedFileHighlight?.endLine,
    selectedFileFocusNonce,
  ]);

  const selectedFileProject = useMemo(() => {
    if (!selectedFile?.project_id) return null;
    return projects.find((p) => p.id === selectedFile.project_id) ?? null;
  }, [projects, selectedFile?.project_id]);

  const highlightBadge = useMemo(() => {
    if (!selectedFileHighlight) return null;
    return selectedFileHighlight.startLine === selectedFileHighlight.endLine
      ? `L${selectedFileHighlight.startLine}`
      : `L${selectedFileHighlight.startLine}-L${selectedFileHighlight.endLine}`;
  }, [selectedFileHighlight]);

  const entries = fileTreeByPath[currentTreePath] ?? [];
  const filteredEntries = useMemo(() => {
    if (!entryFilter.trim()) return entries;
    return rankFuzzy(entries, entryFilter, (entry) => entry.name).map((r) => r.item);
  }, [entries, entryFilter]);

  const breadcrumbs = currentTreePath ? currentTreePath.split('/').filter(Boolean) : [];
  const dirtyTotal = gitStatus
    ? gitStatus.staged.length + gitStatus.unstaged.length + gitStatus.untracked.length
    : 0;
  const bucketTrees = useMemo(() => groupGitStatusByBucket(gitStatus), [gitStatus]);

  const commitDiffFiles = useMemo(
    () => (selectedCommitDiff?.data?.diff ? parseUnifiedDiff(selectedCommitDiff.data.diff) : []),
    [selectedCommitDiff?.data?.diff]
  );

  const handleCopyFilePath = useCallback(async (path: string) => {
    try {
      await navigator.clipboard.writeText(path);
      setCopiedFilePath(true);
      if (copyFileTimerRef.current !== null) clearTimeout(copyFileTimerRef.current);
      copyFileTimerRef.current = setTimeout(() => {
        copyFileTimerRef.current = null;
        setCopiedFilePath(false);
      }, 1500);
    } catch {
      // ignore clipboard errors
    }
  }, []);

  const handleCopyCommitHash = useCallback(async (hash: string) => {
    try {
      await navigator.clipboard.writeText(hash);
      setCopiedCommitHash(true);
      if (copyHashTimerRef.current !== null) clearTimeout(copyHashTimerRef.current);
      copyHashTimerRef.current = setTimeout(() => {
        copyHashTimerRef.current = null;
        setCopiedCommitHash(false);
      }, 1500);
    } catch {
      // ignore clipboard errors
    }
  }, []);

  const handleInsertRef = useCallback(
    (ref: string) => {
      insertComposerReference(ref);
      pushToast({ kind: 'info', title: `已插入引用 ${ref}` });
    },
    [insertComposerReference, pushToast]
  );

  const handlePreviewLineClick = useCallback(
    (path: string, lineNum: number, event: MouseEvent<HTMLButtonElement>) => {
      const anchor = event.shiftKey && previewAnchorLine !== null ? previewAnchorLine : lineNum;
      const startLine = Math.min(anchor, lineNum);
      const endLine = Math.max(anchor, lineNum);
      if (!event.shiftKey || previewAnchorLine === null) {
        setPreviewAnchorLine(lineNum);
      }
      setPreviewSelectedRange({ startLine, endLine });
      handleInsertRef(formatLineReference(path, startLine, endLine));
    },
    [handleInsertRef, previewAnchorLine]
  );

  const openFileInDiff = useCallback(
    (path: string, staged: boolean) => {
      void openFileInDiffStore(path, staged);
    },
    [openFileInDiffStore]
  );

  const runGitAction = useCallback(
    async (key: string, task: () => Promise<boolean>, successTitle?: string) => {
      setBusyKey(key);
      try {
        const ok = await task();
        if (ok && successTitle) {
          pushToast({ kind: 'success', title: successTitle });
        }
        return ok;
      } finally {
        setBusyKey(null);
      }
    },
    [pushToast]
  );

  const handleCommit = useCallback(async () => {
    const trimmed = commitMessage.trim();
    if (!trimmed || committing || demoMode || gitWritesUnsupported) return;
    if (!gitStatus || gitStatus.staged.length === 0) return;
    setCommitting(true);
    try {
      const ok = await gitCommit({ message: trimmed }, activeProject?.id);
      if (ok) {
        setCommitMessage('');
        pushToast({ kind: 'success', title: '已创建本地提交' });
      }
    } finally {
      setCommitting(false);
    }
  }, [activeProject?.id, commitMessage, committing, demoMode, gitCommit, gitStatus, gitWritesUnsupported, pushToast]);

  const toggleBucket = (bucket: ChangeBucket) => {
    setCollapsedBuckets((prev) => {
      const next = new Set(prev);
      if (next.has(bucket)) next.delete(bucket);
      else next.add(bucket);
      return next;
    });
  };

  const toggleDir = (key: string) => {
    setCollapsedDirs((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const renderStatusTree = (nodes: readonly FileTreeNode[], bucket: ChangeBucket, depth: number) =>
    nodes.map((node) => {
      if (node.kind === 'dir') {
        const dirKey = `${bucket}:${node.path}`;
        const isOpen = !collapsedDirs.has(dirKey);
        return (
          <div key={dirKey}>
            <button
              type="button"
              onClick={() => toggleDir(dirKey)}
              style={{ paddingLeft: 6 + depth * 12 }}
              className="flex w-full items-center gap-1 rounded-md py-1 pr-2 text-left text-[11px] text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              {isOpen ? (
                <ChevronDown className="h-3 w-3 shrink-0" />
              ) : (
                <ChevronRight className="h-3 w-3 shrink-0" />
              )}
              <Folder className="h-3 w-3 shrink-0 text-[var(--accent)]" />
              <span title={node.path} className="min-w-0 flex-1 truncate font-mono">
                {node.name}
              </span>
              <span className="text-[10px] tabular-nums text-[var(--ink-faint)]">
                {node.fileCount}
              </span>
            </button>
            {isOpen && renderStatusTree(node.children, bucket, depth + 1)}
          </div>
        );
      }

      const rowKey = `${bucket}:${node.path}`;
      const isBusy = busyKey !== null;
      const isConfirming = bucket !== 'staged' && confirmDiscardPath === rowKey;
      const writeDisabled = demoMode || gitWritesUnsupported || isBusy;

      return (
        <div
          key={rowKey}
          style={{ paddingLeft: 16 + depth * 12 }}
          className="group flex items-center justify-between gap-1 rounded-md py-1 pr-1.5 text-[11.5px] transition hover:bg-[var(--bg-surface-hover)]"
        >
          <button
            type="button"
            onClick={() => openFileInDiff(node.path, bucket === 'staged')}
            title={`查看差异：${node.path}`}
            className="flex min-w-0 flex-1 items-center gap-1.5 text-left"
          >
            <span
              className={`inline-flex h-4 w-4 shrink-0 items-center justify-center rounded font-mono text-[9.5px] font-bold ${statusBadgeClass(node.status)}`}
            >
              {node.status}
            </span>
            <span className="truncate font-mono text-[11px] text-[var(--ink-primary)]">
              {node.name}
            </span>
            {(node.additions > 0 || node.deletions > 0) && (
              <span className="shrink-0 font-mono text-[10px] tabular-nums">
                <span className="text-[var(--ok)]">+{node.additions}</span>{' '}
                <span className="text-[var(--danger)]">-{node.deletions}</span>
              </span>
            )}
          </button>

          {!gitWritesUnsupported && (
            isConfirming ? (
              <div className="flex shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--danger)]/35 bg-[var(--danger-soft)] px-1.5 py-0.5 text-[10px]">
                <span className="font-medium text-[var(--danger)]">丢弃改动？</span>
                <button
                  type="button"
                  disabled={writeDisabled}
                  onClick={() =>
                    void runGitAction(
                      `discard:${rowKey}`,
                      () => gitDiscard({ paths: [node.path] }, activeProject?.id),
                      `已丢弃改动：${node.path}`
                    ).then((ok) => {
                      if (ok) setConfirmDiscardPath(null);
                    })
                  }
                  className="whitespace-nowrap rounded bg-[var(--danger)] px-1.5 py-0.5 font-medium text-white hover:opacity-90 disabled:opacity-50"
                >
                  确认
                </button>
                <button
                  type="button"
                  disabled={isBusy}
                  onClick={() => setConfirmDiscardPath(null)}
                  className="whitespace-nowrap rounded px-1 py-0.5 text-[var(--ink-secondary)] hover:bg-[var(--bg-surface)]"
                >
                  取消
                </button>
              </div>
            ) : (
              <div className="flex shrink-0 items-center gap-0.5 opacity-80 transition group-hover:opacity-100">
                {bucket === 'staged' ? (
                  <button
                    type="button"
                    disabled={writeDisabled}
                    onClick={() =>
                      void runGitAction(`unstage:${rowKey}`, () =>
                        gitUnstage({ paths: [node.path] }, activeProject?.id)
                      )
                    }
                    title={demoMode ? '演示模式仅只读' : '取消暂存'}
                    aria-label={`取消暂存 ${node.path}`}
                    className="flex h-5 w-5 items-center justify-center rounded text-[var(--ink-muted)] hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)] disabled:opacity-35"
                  >
                    <Minus className="h-3 w-3" />
                  </button>
                ) : (
                  <>
                    <button
                      type="button"
                      disabled={writeDisabled}
                      onClick={() =>
                        void runGitAction(`stage:${rowKey}`, () =>
                          gitStage({ paths: [node.path] }, activeProject?.id)
                        )
                      }
                      title={demoMode ? '演示模式仅只读' : '暂存'}
                      aria-label={`暂存 ${node.path}`}
                      className="flex h-5 w-5 items-center justify-center rounded text-[var(--ink-muted)] hover:bg-[var(--ok-soft)] hover:text-[var(--ok)] disabled:opacity-35"
                    >
                      <Plus className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      disabled={writeDisabled}
                      onClick={() => setConfirmDiscardPath(rowKey)}
                      title={demoMode ? '演示模式仅只读' : '丢弃改动'}
                      aria-label={`丢弃改动 ${node.path}`}
                      className="flex h-5 w-5 items-center justify-center rounded text-[var(--ink-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)] disabled:opacity-35"
                    >
                      <Undo2 className="h-3 w-3" />
                    </button>
                  </>
                )}
              </div>
            )
          )}
        </div>
      );
    });

  const modHint = isMacPlatform() ? '⌘↵' : 'Ctrl+↵';
  const branches = branchesRes?.branches ?? [];

  return (
    <div className="flex h-full flex-col">
      {/* Sub-tab header + Worktrees & native desktop actions */}
      <div className="flex shrink-0 items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-3 py-2">
        <div className="flex shrink-0 items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-0.5 text-[11px]">
          <button
            type="button"
            onClick={() => setSubTab('files')}
            className={`shrink-0 whitespace-nowrap rounded-md px-2 py-0.5 font-medium transition ${
              subTab === 'files'
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
            }`}
          >
            文件
          </button>
          <button
            type="button"
            onClick={() => setSubTab('git')}
            title={dirtyTotal > 0 ? `Git 历史（${dirtyTotal} 项改动）` : 'Git 历史'}
            className={`flex shrink-0 items-center gap-1 whitespace-nowrap rounded-md px-2 py-0.5 font-medium transition ${
              subTab === 'git'
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
            }`}
          >
            <span>Git 历史</span>
            {dirtyTotal > 0 && (
              <span
                aria-hidden="true"
                className="rounded-full bg-[var(--accent-soft)] px-1.5 text-[9.5px] font-semibold tabular-nums text-[var(--accent-ink)]"
              >
                {dirtyTotal}
              </span>
            )}
          </button>
        </div>

        <div className="flex shrink-0 items-center gap-1">
          {activeProject && (
            <button
              type="button"
              onClick={() => onOpenWorktrees(activeProject.id)}
              title={
                worktreesUnsupported
                  ? '当前 agy-bridge 版本不支持 Git Worktree'
                  : '管理 Git Worktree'
              }
              className={`inline-flex h-6 shrink-0 items-center gap-1 whitespace-nowrap rounded-md border px-2 text-[11px] font-medium transition ${
                worktreesUnsupported
                  ? 'border-[var(--border-subtle)] text-[var(--ink-faint)]'
                  : 'border-[var(--border-subtle)] bg-[var(--bg-surface)] text-[var(--ink-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)]'
              }`}
            >
              <GitFork className="h-3 w-3 shrink-0" />
              <span>Worktree</span>
            </button>
          )}
          {activeServer?.isLocal && activeProject && (
            <div className="flex items-center gap-0.5">
              <button
                type="button"
                onClick={() => void tauri.openInExplorer(activeProject.path)}
                title="在资源管理器中打开"
                aria-label="在资源管理器中打开"
                className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <FolderOpen className="h-3.5 w-3.5" />
              </button>
              <button
                type="button"
                onClick={() => void tauri.openInEditor(activeProject.path)}
                title="在 VS Code 中打开"
                aria-label="在 VS Code 中打开"
                className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <Code2 className="h-3.5 w-3.5" />
              </button>
              <button
                type="button"
                onClick={() => void tauri.openInTerminal(activeProject.path)}
                title="在外部 Terminal 中打开"
                aria-label="在外部 Terminal 中打开"
                className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <Terminal className="h-3.5 w-3.5" />
              </button>
            </div>
          )}
        </div>
      </div>

      {subTab === 'files' ? (
        <div className="flex min-h-0 flex-1 flex-col">
          {/* Breadcrumb */}
          <div className="flex shrink-0 flex-wrap items-center gap-1 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[11.5px]">
            <button
              type="button"
              onClick={() => void loadTreePath('')}
              className="min-w-0 truncate font-medium text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
            >
              {activeProject?.name || '根目录'}
            </button>
            {breadcrumbs.map((seg, i) => {
              const path = breadcrumbs.slice(0, i + 1).join('/');
              return (
                <span key={path} className="flex min-w-0 items-center gap-1">
                  <ChevronRight className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" />
                  <button
                    type="button"
                    onClick={() => void loadTreePath(path)}
                    className="truncate text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
                  >
                    {seg}
                  </button>
                </span>
              );
            })}
            {activeProject && (
              <button
                type="button"
                disabled={refreshingFiles}
                onClick={() => {
                  setRefreshingFiles(true);
                  void Promise.allSettled([
                    loadTreePath(currentTreePath),
                    ensureWorkspaceFileIndex({ refresh: true }),
                  ]).finally(() => setRefreshingFiles(false));
                }}
                aria-label="刷新文件索引"
                title="刷新文件索引（跳过缓存）"
                className="ml-auto flex h-5 w-5 shrink-0 items-center justify-center rounded text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-45"
              >
                <RefreshCw className={`h-3 w-3 ${refreshingFiles ? 'animate-spin' : ''}`} />
              </button>
            )}
          </div>

          {/* Filter bar when directory has several entries */}
          {entries.length > 6 && (
            <div className="shrink-0 border-b border-[var(--border-subtle)] px-2 py-1.5">
              <div className="relative flex items-center">
                <Search className="pointer-events-none absolute left-2 h-3 w-3 text-[var(--ink-faint)]" />
                <input
                  value={entryFilter}
                  onChange={(e) => setEntryFilter(e.target.value)}
                  {...filterIme.compositionProps}
                  placeholder="过滤当前目录…"
                  aria-label="筛选目录条目"
                  className="w-full rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] py-1 pr-6 pl-6 text-[11px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:bg-[var(--bg-surface)] focus:outline-none"
                />
                {entryFilter && (
                  <button
                    type="button"
                    onClick={() => setEntryFilter('')}
                    aria-label="清除目录筛选"
                    className="absolute right-1.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
                  >
                    <X className="h-3 w-3" />
                  </button>
                )}
              </div>
            </div>
          )}

          {/* Directory list */}
          <div className="max-h-44 shrink-0 space-y-0.5 overflow-y-auto border-b border-[var(--border-subtle)] p-2">
            {filteredEntries.map((entry) => (
              <div
                key={entry.path}
                className={`group flex items-center gap-1 rounded-lg transition ${
                  selectedFile?.path === entry.path
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                }`}
              >
                <button
                  type="button"
                  onClick={() =>
                    entry.is_dir ? void loadTreePath(entry.path) : void openProjectFile(entry.path)
                  }
                  className="flex min-w-0 flex-1 items-center gap-2 px-2 py-1 text-left text-[12px]"
                >
                  {entry.is_dir ? (
                    <Folder className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" strokeWidth={1.75} />
                  ) : (
                    <FileCode2 className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" strokeWidth={1.75} />
                  )}
                  <span className="truncate font-mono text-[11.5px]">{entry.name}</span>
                </button>
                {!entry.is_dir && (
                  <button
                    type="button"
                    onClick={() => handleInsertRef(`@${entry.path}`)}
                    title={`插入 @${entry.path}`}
                    aria-label={`引用 ${entry.path}`}
                    className="mr-1 flex h-5 w-5 shrink-0 items-center justify-center rounded text-[var(--ink-faint)] opacity-0 transition hover:bg-[var(--accent-soft)] hover:text-[var(--accent-ink)] group-hover:opacity-100 focus-visible:opacity-100"
                  >
                    <AtSign className="h-3 w-3" />
                  </button>
                )}
              </div>
            ))}
            {filteredEntries.length === 0 && (
              <div className="px-2 py-3 text-center text-[11.5px] text-[var(--ink-faint)]">
                {entries.length === 0 ? '空目录' : '无匹配项'}
              </div>
            )}
          </div>

          {/* Read-only syntax-highlighted file preview */}
          <div
            ref={previewContainerRef}
            data-testid="file-preview-pane"
            className="min-h-0 flex-1 overflow-auto bg-[var(--bg-canvas)]"
          >
            {selectedFile ? (
              <div>
                <div
                  data-testid="file-preview-header"
                  className="sticky top-0 z-10 flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1 text-[11px] font-mono text-[var(--ink-muted)]"
                >
                  <div className="flex min-w-0 items-center gap-1.5">
                    {selectedFileProject && selectedFileProject.id !== activeProject?.id && (
                      <span className="shrink-0 rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-sans text-[10px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)]">
                        {selectedFileProject.name}
                      </span>
                    )}
                    <span className="truncate" title={selectedFile.path}>
                      {selectedFile.path}
                    </span>
                  </div>
                  <div className="flex shrink-0 items-center gap-1">
                    {highlightBadge && (
                      <span
                        data-testid="file-preview-line-badge"
                        className="rounded bg-[var(--accent-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--accent-ink)]"
                      >
                        {highlightBadge}
                      </span>
                    )}
                    <span className="mr-0.5">
                      {selectedFile.language || detectLanguageFromPath(selectedFile.path) || 'text'}
                    </span>
                    <button
                      type="button"
                      onClick={() => handleInsertRef(`@${selectedFile.path}`)}
                      title={`插入引用 @${selectedFile.path}`}
                      aria-label={`引用 ${selectedFile.path}`}
                      className="flex h-5 w-5 items-center justify-center rounded text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                    >
                      <AtSign className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      onClick={() => void handleCopyFilePath(selectedFile.path)}
                      title={copiedFilePath ? '已复制路径' : '复制路径'}
                      aria-label={`复制路径 ${selectedFile.path}`}
                      className="flex h-5 w-5 items-center justify-center rounded text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                    >
                      {copiedFilePath ? (
                        <Check className="h-3 w-3 text-[var(--ok)]" />
                      ) : (
                        <Copy className="h-3 w-3" />
                      )}
                    </button>
                  </div>
                </div>
                {selectedFile.is_binary ? (
                  <div className="p-4 text-[12px] text-[var(--ink-muted)]">
                    二进制文件（{selectedFile.size} 字节）— 暂不支持预览。
                  </div>
                ) : (
                  <pre className="m-0 py-3 font-mono text-[11.5px] leading-[1.55] text-[var(--ink-primary)]">
                    {selectedFileLines.map((line, i) => {
                      const lineNum = i + 1;
                      const isHighlighted =
                        (selectedFileHighlight !== null &&
                          lineNum >= selectedFileHighlight.startLine &&
                          lineNum <= selectedFileHighlight.endLine) ||
                        (previewSelectedRange !== null &&
                          lineNum >= previewSelectedRange.startLine &&
                          lineNum <= previewSelectedRange.endLine);
                      return (
                        <div
                          key={i}
                          data-line-number={lineNum}
                          data-highlighted={isHighlighted ? 'true' : undefined}
                          className={`group/line flex border-l-2 pr-3 pl-1 ${
                            isHighlighted
                              ? 'border-[var(--accent)] bg-[var(--accent-soft)]'
                              : 'border-transparent'
                          }`}
                        >
                          <button
                            type="button"
                            onClick={(e) => handlePreviewLineClick(selectedFile.path, lineNum, e)}
                            title={`点击插入 @${selectedFile.path}:L${lineNum}（Shift+点击选择范围）`}
                            className={`relative flex w-9 shrink-0 cursor-pointer select-none items-center justify-end pr-2 text-right text-[10.5px] tabular-nums hover:text-[var(--accent-ink)] ${
                              isHighlighted
                                ? 'font-semibold text-[var(--accent-ink)]'
                                : 'text-[var(--ink-faint)]'
                            }`}
                          >
                            <Plus
                              aria-hidden="true"
                              className="absolute left-0.5 h-2.5 w-2.5 text-[var(--accent-ink)] opacity-0 group-hover/line:opacity-100"
                              strokeWidth={2.5}
                            />
                            <span>{lineNum}</span>
                          </button>
                          <span className="min-w-0 flex-1 whitespace-pre-wrap break-all">
                            <SyntaxLine
                              code={line}
                              language={selectedFile.language || detectLanguageFromPath(selectedFile.path)}
                            />
                          </span>
                        </div>
                      );
                    })}
                  </pre>
                )}
              </div>
            ) : (
              <div className="flex h-full items-center justify-center p-4 text-[12px] text-[var(--ink-faint)]">
                在上方选择文件以只读方式预览。
              </div>
            )}
          </div>
        </div>
      ) : selectedCommitDiff ? (
        /* Commit detail diff view (GET /git/show) */
        <div data-testid="commit-diff-view" className="flex min-h-0 flex-1 flex-col">
          <div className="flex shrink-0 items-center justify-between gap-1.5 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5">
            <button
              type="button"
              onClick={clearCommitDiff}
              aria-label="返回 Git 历史"
              className="inline-flex shrink-0 items-center gap-1 whitespace-nowrap rounded-md px-1.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <ArrowLeft className="h-3.5 w-3.5" />
              <span>返回</span>
            </button>

            <div className="flex items-center gap-1">
              {commitDiffMode === 'split' &&
                commitViewportWidth !== null &&
                commitViewportWidth < SPLIT_DIFF_MIN_WIDTH_PX && (
                  <span
                    data-testid="commit-auto-unified-badge"
                    title={`当前差异区宽度小于 ${SPLIT_DIFF_MIN_WIDTH_PX}px，已自动切换为单栏；加宽右侧栏后自动恢复分栏对比`}
                    className="shrink-0 whitespace-nowrap rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 text-[9.5px] font-medium text-[var(--ink-muted)]"
                  >
                    窄栏单栏
                  </span>
                )}
              <button
                type="button"
                onClick={() => void handleCopyCommitHash(selectedCommitDiff.data?.hash ?? selectedCommitDiff.hash)}
                title={copiedCommitHash ? '已复制完整 SHA' : '复制提交 SHA'}
                className="inline-flex shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 font-mono text-[11px] font-medium text-[var(--accent-ink)] hover:bg-[var(--bg-surface-hover)]"
              >
                <span>{selectedCommitDiff.data?.short_hash || selectedCommitDiff.hash.slice(0, 7)}</span>
                {copiedCommitHash ? (
                  <Check className="h-3 w-3 text-[var(--ok)]" />
                ) : (
                  <Copy className="h-3 w-3" />
                )}
              </button>
              <button
                type="button"
                onClick={() => setCommitDiffWrap((prev) => !prev)}
                aria-label="切换提交差异自动换行"
                aria-pressed={commitDiffWrap}
                title={commitDiffWrap ? '取消自动换行' : '开启自动换行'}
                className={`flex h-6 w-6 shrink-0 items-center justify-center rounded-md ${
                  commitDiffWrap
                    ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                    : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]'
                }`}
              >
                <WrapText className="h-3.5 w-3.5" />
              </button>
              <div className="flex shrink-0 items-center rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-0.5">
                <button
                  type="button"
                  onClick={() => setCommitDiffMode('unified')}
                  aria-label="单栏视图"
                  title="单栏视图"
                  className={`rounded p-0.5 ${
                    commitDiffMode === 'unified'
                      ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                      : 'text-[var(--ink-muted)]'
                  }`}
                >
                  <Rows2 className="h-3 w-3" />
                </button>
                <button
                  type="button"
                  onClick={() => setCommitDiffMode('split')}
                  aria-label="双栏对比"
                  title={
                    commitViewportWidth !== null && commitViewportWidth < SPLIT_DIFF_MIN_WIDTH_PX
                      ? `加宽右侧栏（≥${SPLIT_DIFF_MIN_WIDTH_PX}px）以启用双栏对比`
                      : '双栏对比'
                  }
                  className={`rounded p-0.5 ${
                    commitDiffMode === 'split'
                      ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                      : 'text-[var(--ink-muted)]'
                  }`}
                >
                  <Columns2 className="h-3 w-3" />
                </button>
              </div>
            </div>
          </div>

          <div
            ref={setCommitScrollRoot}
            className="min-h-0 flex-1 space-y-2.5 overflow-y-auto bg-[var(--bg-shell)]/45 p-2.5"
          >
            {selectedCommitDiff.loading ? (
              <div className="flex h-40 items-center justify-center gap-2 text-[12px] text-[var(--ink-muted)]">
                <Loader2 className="h-4 w-4 animate-spin" />
                <span>正在加载提交详情…</span>
              </div>
            ) : selectedCommitDiff.error ? (
              <div className="rounded-xl border border-[var(--danger)]/30 bg-[var(--danger-soft)] p-3 text-[12px] text-[var(--danger)]">
                <div className="font-medium">无法加载提交差异</div>
                <div className="mt-1 break-words opacity-90">{selectedCommitDiff.error}</div>
                <button
                  type="button"
                  onClick={() => void loadCommitDiff(selectedCommitDiff.hash, activeProject?.id)}
                  className="mt-2 rounded-md bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)] hover:bg-[var(--bg-surface-hover)]"
                >
                  重试
                </button>
              </div>
            ) : selectedCommitDiff.data ? (
              <>
                <div className="rounded-xl border border-[var(--border-card)] bg-[var(--bg-surface)] p-3">
                  <div className="text-[12.5px] font-semibold text-[var(--ink-primary)]">
                    {selectedCommitDiff.data.subject || selectedCommitDiff.data.message}
                  </div>
                  {selectedCommitDiff.data.body &&
                    selectedCommitDiff.data.body.trim() !==
                      (selectedCommitDiff.data.subject || '').trim() && (
                      <pre className="mt-1.5 mb-0 whitespace-pre-wrap font-sans text-[11.5px] leading-relaxed text-[var(--ink-secondary)]">
                        {selectedCommitDiff.data.body.trim()}
                      </pre>
                    )}
                  <div className="mt-2 flex flex-wrap items-center justify-between gap-2 text-[11px] text-[var(--ink-muted)]">
                    <span>
                      {selectedCommitDiff.data.author}
                      {selectedCommitDiff.data.email ? ` <${selectedCommitDiff.data.email}>` : ''}
                    </span>
                    <span
                      title={selectedCommitDiff.data.date}
                      className="shrink-0 whitespace-nowrap font-mono text-[10.5px] tabular-nums text-[var(--ink-faint)]"
                    >
                      {formatCommitTimestamp(selectedCommitDiff.data.date)}
                    </span>
                  </div>
                  {selectedCommitDiff.data.stat && (
                    <div className="mt-2 border-t border-[var(--border-subtle)] pt-1.5">
                      <button
                        type="button"
                        onClick={() => setShowCommitStat((prev) => !prev)}
                        className="inline-flex items-center gap-1 text-[10.5px] font-medium text-[var(--ink-muted)] hover:text-[var(--ink-primary)]"
                      >
                        {showCommitStat ? (
                          <ChevronDown className="h-3 w-3" />
                        ) : (
                          <ChevronRight className="h-3 w-3" />
                        )}
                        <span>变更统计摘要</span>
                      </button>
                      {showCommitStat && (
                        <pre className="mt-1 mb-0 overflow-x-auto rounded-lg bg-[var(--bg-surface-subtle)] p-2 font-mono text-[10.5px] text-[var(--ink-secondary)]">
                          {selectedCommitDiff.data.stat}
                        </pre>
                      )}
                    </div>
                  )}
                </div>

                {selectedCommitDiff.data.truncated && (
                  <div
                    role="status"
                    className="flex items-center gap-2 rounded-xl border border-[var(--warn)]/30 bg-[var(--warn-soft)] px-3 py-2 text-[11px] text-[var(--warn)]"
                  >
                    <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
                    <span>该提交 patch 过大已被截断，仅展示前段差异。</span>
                  </div>
                )}

                {commitDiffFiles.length === 0 ? (
                  <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-6 text-center text-[11.5px] text-[var(--ink-faint)]">
                    该提交没有可展示的文本差异。
                  </div>
                ) : (
                  commitDiffFiles.map((file, idx) => (
                    <DiffFileViewer
                      key={`${selectedCommitDiff.hash}:${file.path}`}
                      file={file}
                      fileIndex={idx}
                      mode={commitDiffMode}
                      wrap={commitDiffWrap}
                      containerWidth={commitViewportWidth}
                      lazy={commitDiffFiles.length > 8}
                      observerRoot={commitScrollRoot}
                      onInsertLineRef={(ref) => handleInsertRef(ref)}
                      onOpenFile={(path) => {
                        setSubTab('files');
                        void openProjectFile(path);
                      }}
                    />
                  ))
                )}
              </>
            ) : null}
          </div>
        </div>
      ) : (
        /* Git status + guarded quick-writes + clickable commit log */
        <div className="min-h-0 flex-1 space-y-3 overflow-y-auto p-3">
          {gitStatus && (
            <div className="relative rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 text-[12px]">
              <div className="flex items-center justify-between gap-2">
                {!gitWritesUnsupported && !demoMode && branches.length > 0 ? (
                  <button
                    type="button"
                    disabled={busyKey !== null}
                    onClick={() => setBranchMenuOpen((prev) => !prev)}
                    aria-expanded={branchMenuOpen}
                    className="inline-flex min-w-0 items-center gap-1.5 rounded-md px-1 py-0.5 font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
                  >
                    <GitBranch className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                    <span className="truncate font-mono text-[12px]">
                      {gitStatus.branch || (branchesRes?.detached ? '分离 HEAD' : 'HEAD')}
                    </span>
                    <ChevronDown className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" />
                  </button>
                ) : (
                  <span className="flex min-w-0 items-center gap-1.5 font-medium text-[var(--ink-primary)]">
                    <GitBranch className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                    <span className="truncate font-mono text-[12px]">
                      {gitStatus.branch || '分离 HEAD'}
                    </span>
                  </span>
                )}
                <span className="shrink-0 font-mono text-[11px] tabular-nums text-[var(--ink-muted)]">
                  ↑{gitStatus.ahead} ↓{gitStatus.behind}
                </span>
              </div>

              {effectiveWorktreePath && (
                <div className="mt-1.5">
                  <span
                    data-testid="active-worktree-pill"
                    title={effectiveWorktreePath}
                    className="inline-flex max-w-full items-center gap-1 rounded-md bg-[var(--accent-soft)] px-2 py-0.5 font-mono text-[10.5px] font-medium text-[var(--accent-ink)]"
                  >
                    <GitFork className="h-3 w-3 shrink-0" />
                    <span className="truncate">wt:{worktreeSlug || effectiveWorktreePath}</span>
                  </span>
                </div>
              )}

              <div className="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-0.5 text-[11px] tabular-nums text-[var(--ink-muted)]">
                <span>已暂存：{gitStatus.staged.length}</span>
                <span>未暂存：{gitStatus.unstaged.length}</span>
                <span>未跟踪：{gitStatus.untracked.length}</span>
              </div>

              {branchMenuOpen && branches.length > 0 && (
                <div className="mt-2 max-h-44 space-y-0.5 overflow-y-auto rounded-lg border border-[var(--border-card)] bg-[var(--bg-canvas)] p-1 shadow-[var(--shadow-popover)]">
                  {branches.map((b) => (
                    <button
                      key={b.name}
                      type="button"
                      disabled={b.current || busyKey !== null}
                      onClick={() => {
                        setBranchMenuOpen(false);
                        void runGitAction(
                          `checkout:${b.name}`,
                          () => gitCheckout({ branch: b.name }, activeProject?.id),
                          `已切换到分支 ${b.name}`
                        );
                      }}
                      className={`flex w-full items-center justify-between gap-2 rounded-md px-2 py-1 text-left text-[11.5px] transition ${
                        b.current
                          ? 'bg-[var(--accent-soft)] font-medium text-[var(--accent-ink)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                      }`}
                    >
                      <span className="flex min-w-0 items-center gap-1.5">
                        {b.current ? (
                          <Check className="h-3 w-3 shrink-0" />
                        ) : (
                          <span className="w-3 shrink-0" />
                        )}
                        <span className="truncate font-mono">{b.name}</span>
                      </span>
                      <span className="shrink-0 font-mono text-[10px] text-[var(--ink-faint)]">
                        {b.short_hash}
                      </span>
                    </button>
                  ))}
                </div>
              )}
            </div>
          )}

          {gitWritesUnsupported && (
            <div
              data-testid="git-writes-unsupported-hint"
              className="rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 text-[11px] text-[var(--ink-muted)]"
            >
              当前 <code className="font-mono">agy-bridge</code> 版本不支持 Git 写操作，已自动切换为只读模式。
            </div>
          )}

          {/* Guarded local commit box (never pushes) */}
          {gitStatus && !gitWritesUnsupported && (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5">
              <textarea
                rows={2}
                value={commitMessage}
                disabled={demoMode || committing}
                onChange={(e) => setCommitMessage(e.target.value)}
                {...commitIme.compositionProps}
                onKeyDown={(e) => {
                  if (commitIme.isComposing(e)) return;
                  if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
                    e.preventDefault();
                    void handleCommit();
                  }
                }}
                placeholder={
                  demoMode
                    ? '演示模式仅支持只读预览'
                    : '输入提交说明（仅本地提交，不会推送）…'
                }
                aria-label="提交说明"
                className="w-full resize-none rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 text-[12px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:bg-[var(--bg-canvas)] focus:outline-none disabled:opacity-60"
              />
              <div className="mt-1.5 flex items-center justify-between gap-2">
                <span className="text-[10.5px] text-[var(--ink-faint)]">
                  仅本地提交 · {modHint}
                </span>
                <button
                  type="button"
                  disabled={
                    demoMode ||
                    committing ||
                    !commitMessage.trim() ||
                    gitStatus.staged.length === 0
                  }
                  onClick={() => void handleCommit()}
                  className="inline-flex items-center gap-1 rounded-lg bg-[var(--ink-primary)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--bg-surface)] transition hover:opacity-90 disabled:opacity-40"
                >
                  {committing && <Loader2 className="h-3 w-3 animate-spin" />}
                  <span>提交 ({gitStatus.staged.length})</span>
                </button>
              </div>
            </div>
          )}

          {/* Grouped Working Tree Changes */}
          {gitStatus && dirtyTotal > 0 && (
            <div className="space-y-2">
              {(
                [
                  {
                    bucket: 'staged' as const,
                    label: '已暂存改动',
                    count: gitStatus.staged.length,
                    actionLabel: '全部取消暂存',
                    onBulk: () =>
                      void runGitAction('unstage:all', () =>
                        gitUnstage({ all: true }, activeProject?.id)
                      ),
                  },
                  {
                    bucket: 'unstaged' as const,
                    label: '未暂存改动',
                    count: gitStatus.unstaged.length,
                    actionLabel: '全部暂存',
                    onBulk: () =>
                      void runGitAction('stage:all', () =>
                        gitStage({ all: true }, activeProject?.id)
                      ),
                  },
                  {
                    bucket: 'untracked' as const,
                    label: '未跟踪文件',
                    count: gitStatus.untracked.length,
                    actionLabel: gitStatus.unstaged.length === 0 ? '全部暂存' : undefined,
                    onBulk:
                      gitStatus.unstaged.length === 0
                        ? () =>
                            void runGitAction('stage:all', () =>
                              gitStage({ all: true }, activeProject?.id)
                            )
                        : undefined,
                  },
                ] as const
              )
                .filter((section) => section.count > 0)
                .map((section) => {
                  const open = !collapsedBuckets.has(section.bucket);
                  return (
                    <div
                      key={section.bucket}
                      className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5"
                    >
                      <div className="flex items-center justify-between gap-2 px-1 py-0.5">
                        <button
                          type="button"
                          onClick={() => toggleBucket(section.bucket)}
                          className="flex items-center gap-1 text-[10.5px] font-semibold uppercase tracking-wider text-[var(--ink-muted)] hover:text-[var(--ink-primary)]"
                        >
                          {open ? (
                            <ChevronDown className="h-3 w-3" />
                          ) : (
                            <ChevronRight className="h-3 w-3" />
                          )}
                          <span>
                            {section.label} ({section.count})
                          </span>
                        </button>
                        {!gitWritesUnsupported && section.actionLabel && section.onBulk && (
                          <button
                            type="button"
                            disabled={demoMode || busyKey !== null}
                            onClick={section.onBulk}
                            className="shrink-0 whitespace-nowrap rounded px-1.5 py-0.5 text-[10.5px] font-medium text-[var(--accent-ink)] transition hover:bg-[var(--accent-soft)] disabled:opacity-40"
                          >
                            {section.actionLabel}
                          </button>
                        )}
                      </div>
                      {open && (
                        <div className="mt-0.5 space-y-0.5">
                          {renderStatusTree(bucketTrees[section.bucket], section.bucket, 0)}
                        </div>
                      )}
                    </div>
                  );
                })}
            </div>
          )}

          {/* Recent Commits (clickable -> GET /git/show) */}
          <div className="space-y-1.5">
            <div className="text-[10.5px] font-semibold tracking-wider text-[var(--ink-faint)]">
              最近提交
            </div>
            {gitLog.map((c) => (
              <button
                key={c.hash}
                type="button"
                onClick={() => void loadCommitDiff(c.hash, activeProject?.id)}
                className="group block w-full rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-2 text-left transition hover:border-[var(--border-strong)] hover:bg-[var(--bg-surface-hover)]/60"
              >
                <div className="flex items-center justify-between gap-2 text-[11px]">
                  <span className="flex items-center gap-1 font-mono font-medium text-[var(--accent-ink)]">
                    <GitCommitHorizontal className="h-3.5 w-3.5" />
                    {c.short_hash || c.hash.slice(0, 7)}
                  </span>
                  <span className="flex shrink-0 items-center gap-1 whitespace-nowrap text-[var(--ink-faint)]">
                    <span title={c.date} className="tabular-nums">
                      {formatCommitTimestamp(c.date)}
                    </span>
                    <ChevronRight className="h-3 w-3 opacity-0 transition group-hover:opacity-100" />
                  </span>
                </div>
                <div
                  className={`mt-0.5 text-[12px] ${
                    c.message?.trim()
                      ? 'font-medium text-[var(--ink-primary)]'
                      : 'italic text-[var(--ink-faint)]'
                  }`}
                >
                  {c.message?.trim() || '（无提交说明）'}
                </div>
                <div className="mt-0.5 text-[11px] text-[var(--ink-muted)]">{c.author}</div>
              </button>
            ))}
            {gitLog.length === 0 && (
              <div className="text-[12px] text-[var(--ink-faint)]">暂无提交历史。</div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
