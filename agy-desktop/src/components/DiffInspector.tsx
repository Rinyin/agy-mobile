import { useCallback, useEffect, useMemo, useRef, useState, type KeyboardEvent } from 'react';
import {
  AlertTriangle,
  ChevronDown,
  ChevronRight,
  ChevronUp,
  ChevronsDownUp,
  ChevronsUpDown,
  Columns2,
  FileDiff,
  Folder,
  FolderOpen,
  Minus,
  PanelLeft,
  Plus,
  Rows2,
  Search,
  Undo2,
  WrapText,
  X,
} from 'lucide-react';
import {
  buildDiffFilesTree,
  type FileTreeNode,
} from '../lib/fileTreeBuilder';
import { fuzzyMatch } from '../lib/fuzzy';
import { isImeComposing, useImeComposition } from '../lib/ime';
import { useAppStore } from '../state/useAppStore';
import type { GitDiffFile } from '../types/models';
import {
  DiffFileViewer,
  SPLIT_DIFF_MIN_WIDTH_PX,
  statusBadgeClass,
  type DiffLineRange,
  type DiffLineReferenceMeta,
} from './DiffFileViewer';

const LAZY_FILE_THRESHOLD = 8;
const SIDE_TREE_MIN_WIDTH = 440;

interface HunkCursor {
  id: string;
  fileIndex: number;
  filePath: string;
  hunkIndex: number;
}

function isEditableTarget(target: EventTarget | null): boolean {
  if (!(target instanceof HTMLElement)) return false;
  if (target.isContentEditable) return true;
  const tag = target.tagName;
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT';
}

function fileCardAnchorId(index: number): string {
  return `diff-card-${index}`;
}

export function DiffInspector() {
  const diffFiles = useAppStore((s) => s.diffFiles);
  const gitDiffTruncated = useAppStore((s) => s.gitDiffTruncated);
  const diffStaged = useAppStore((s) => s.diffStaged);
  const diffViewMode = useAppStore((s) => s.diffViewMode);
  const selectedDiffPath = useAppStore((s) => s.selectedDiffPath);
  const gitStatus = useAppStore((s) => s.gitStatus);
  const rightPaneWidth = useAppStore((s) => s.rightPaneWidth);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const demoMode = useAppStore((s) => s.demoMode);
  const gitWritesUnsupported = useAppStore(
    (s) => Boolean(s.unsupportedCapabilitiesByServer[s.activeServerId]?.gitBranches)
  );

  const setDiffStaged = useAppStore((s) => s.setDiffStaged);
  const setDiffViewMode = useAppStore((s) => s.setDiffViewMode);
  const selectDiffPath = useAppStore((s) => s.selectDiffPath);
  const insertComposerReference = useAppStore((s) => s.insertComposerReference);
  const pushToast = useAppStore((s) => s.pushToast);
  const openProjectFile = useAppStore((s) => s.openProjectFile);
  const setRightPaneTab = useAppStore((s) => s.setRightPaneTab);
  const gitStage = useAppStore((s) => s.gitStage);
  const gitUnstage = useAppStore((s) => s.gitUnstage);
  const gitDiscard = useAppStore((s) => s.gitDiscard);

  const [wrap, setWrap] = useState(false);
  const [treeToggleOverride, setTreeToggleOverride] = useState<boolean | null>(null);
  const [treeFilter, setTreeFilter] = useState('');
  const [collapsedDirs, setCollapsedDirs] = useState<ReadonlySet<string>>(() => new Set());
  const [collapsedFiles, setCollapsedFiles] = useState<ReadonlySet<string>>(() => new Set());
  const [activeHunkIndex, setActiveHunkIndex] = useState(-1);
  const [selectedRef, setSelectedRef] = useState<{ path: string; range: DiffLineRange } | null>(null);
  const [confirmDiscardPath, setConfirmDiscardPath] = useState<string | null>(null);
  const [busyPath, setBusyPath] = useState<string | null>(null);

  const scrollContainerRef = useRef<HTMLDivElement>(null);
  const [scrollRoot, setScrollRoot] = useState<HTMLDivElement | null>(null);
  const [viewportWidth, setViewportWidth] = useState<number | null>(null);
  const setScrollContainerNode = useCallback((node: HTMLDivElement | null) => {
    scrollContainerRef.current = node;
    setScrollRoot(node);
  }, []);
  const filterIme = useImeComposition();

  useEffect(() => {
    if (!scrollRoot) {
      setViewportWidth(null);
      return;
    }
    const updateWidth = (raw: number) => {
      if (raw > 0) setViewportWidth((prev) => (prev === Math.round(raw) ? prev : Math.round(raw)));
    };
    updateWidth(scrollRoot.getBoundingClientRect().width);
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver((entries) => {
      for (const entry of entries) {
        updateWidth(entry.contentRect.width);
      }
    });
    observer.observe(scrollRoot);
    return () => observer.disconnect();
  }, [scrollRoot]);

  const isAutoUnified =
    diffViewMode === 'split' && viewportWidth !== null && viewportWidth < SPLIT_DIFF_MIN_WIDTH_PX;

  const isWidePane = rightPaneWidth >= SIDE_TREE_MIN_WIDTH;
  const treeVisible = treeToggleOverride ?? isWidePane;

  const untrackedPaths = useMemo(
    () => new Set((gitStatus?.untracked ?? []).map((entry) => entry.path)),
    [gitStatus?.untracked]
  );

  const displayFiles = useMemo<GitDiffFile[]>(() => {
    if (diffStaged || !gitStatus || gitStatus.untracked.length === 0) {
      return diffFiles;
    }
    const existing = new Set(diffFiles.map((f) => f.path));
    const extras: GitDiffFile[] = gitStatus.untracked
      .filter((entry) => !existing.has(entry.path))
      .map((entry) => ({
        path: entry.path,
        oldPath: null,
        status: '?',
        additions: entry.additions,
        deletions: entry.deletions,
        hunks: [],
        rawPatch: '',
      }));
    return extras.length > 0 ? [...diffFiles, ...extras] : diffFiles;
  }, [diffFiles, diffStaged, gitStatus]);

  const filteredTreeFiles = useMemo(() => {
    const q = treeFilter.trim();
    if (!q) return displayFiles;
    return displayFiles.filter((file) => fuzzyMatch(q, file.path) !== null);
  }, [displayFiles, treeFilter]);

  const fileTree = useMemo(
    () => buildDiffFilesTree(filteredTreeFiles, { staged: diffStaged, untrackedPaths }),
    [filteredTreeFiles, diffStaged, untrackedPaths]
  );

  const hunks = useMemo<HunkCursor[]>(() => {
    const list: HunkCursor[] = [];
    displayFiles.forEach((file, fileIndex) => {
      file.hunks.forEach((hunk, hunkIndex) => {
        if (hunk.lines.some((line) => line.type === 'header' && line.content.startsWith('@@ '))) {
          list.push({
            id: `${fileIndex}:${hunkIndex}`,
            fileIndex,
            filePath: file.path,
            hunkIndex,
          });
        }
      });
    });
    return list;
  }, [displayFiles]);

  useEffect(() => {
    setActiveHunkIndex(-1);
    setConfirmDiscardPath(null);
    setSelectedRef(null);
  }, [diffStaged, activeServerId]);

  useEffect(() => {
    if (activeHunkIndex >= hunks.length) {
      setActiveHunkIndex(hunks.length > 0 ? hunks.length - 1 : -1);
    }
  }, [activeHunkIndex, hunks.length]);

  const totals = useMemo(() => {
    let additions = 0;
    let deletions = 0;
    for (const file of displayFiles) {
      additions += file.additions;
      deletions += file.deletions;
    }
    return { additions, deletions };
  }, [displayFiles]);

  const unstagedCount = gitStatus
    ? gitStatus.unstaged.length + gitStatus.untracked.length
    : diffStaged
      ? 0
      : displayFiles.length;
  const stagedCount = gitStatus ? gitStatus.staged.length : diffStaged ? displayFiles.length : 0;

  const activeHunkId = activeHunkIndex >= 0 ? hunks[activeHunkIndex]?.id ?? null : null;
  const allCollapsed =
    displayFiles.length > 0 && displayFiles.every((file) => collapsedFiles.has(file.path));

  const scrollToHunk = useCallback((cursor: HunkCursor) => {
    setCollapsedFiles((prev) => {
      if (!prev.has(cursor.filePath)) return prev;
      const next = new Set(prev);
      next.delete(cursor.filePath);
      return next;
    });
    selectDiffPath(cursor.filePath);
    requestAnimationFrame(() => {
      const container = scrollContainerRef.current;
      if (!container) return;
      const anchor = container.querySelector<HTMLElement>(`[data-hunk-anchor="${cursor.id}"]`);
      if (anchor) {
        anchor.scrollIntoView?.({ block: 'center', behavior: 'smooth' });
        return;
      }
      const card = container.querySelector<HTMLElement>(`#${fileCardAnchorId(cursor.fileIndex)}`);
      card?.scrollIntoView?.({ block: 'start', behavior: 'smooth' });
    });
  }, [selectDiffPath]);

  const stepHunk = useCallback(
    (delta: 1 | -1) => {
      if (hunks.length === 0) return;
      setActiveHunkIndex((prev) => {
        const nextIdx =
          prev === -1
            ? delta > 0
              ? 0
              : hunks.length - 1
            : (prev + delta + hunks.length) % hunks.length;
        scrollToHunk(hunks[nextIdx]);
        return nextIdx;
      });
    },
    [hunks, scrollToHunk]
  );

  const handleRootKeyDown = useCallback(
    (event: KeyboardEvent<HTMLDivElement>) => {
      if (isImeComposing(event) || isEditableTarget(event.target)) return;
      if (event.ctrlKey || event.metaKey || event.altKey) return;
      if (event.key === '[' || event.key === 'p') {
        if (hunks.length === 0) return;
        event.preventDefault();
        stepHunk(-1);
      } else if (event.key === ']' || event.key === 'n') {
        if (hunks.length === 0) return;
        event.preventDefault();
        stepHunk(1);
      }
    },
    [hunks.length, stepHunk]
  );

  const handleSelectTreeFile = useCallback(
    (path: string) => {
      selectDiffPath(path);
      setCollapsedFiles((prev) => {
        if (!prev.has(path)) return prev;
        const next = new Set(prev);
        next.delete(path);
        return next;
      });
      const idx = displayFiles.findIndex((f) => f.path === path);
      if (idx >= 0) {
        requestAnimationFrame(() => {
          const card = scrollContainerRef.current?.querySelector<HTMLElement>(
            `#${fileCardAnchorId(idx)}`
          );
          card?.scrollIntoView?.({ block: 'start', behavior: 'smooth' });
        });
      }
    },
    [displayFiles, selectDiffPath]
  );

  const toggleDir = useCallback((dirPath: string) => {
    setCollapsedDirs((prev) => {
      const next = new Set(prev);
      if (next.has(dirPath)) next.delete(dirPath);
      else next.add(dirPath);
      return next;
    });
  }, []);

  const toggleFile = useCallback((filePath: string) => {
    setCollapsedFiles((prev) => {
      const next = new Set(prev);
      if (next.has(filePath)) next.delete(filePath);
      else next.add(filePath);
      return next;
    });
  }, []);

  const toggleAllFiles = useCallback(() => {
    if (allCollapsed) {
      setCollapsedFiles(new Set());
    } else {
      setCollapsedFiles(new Set(displayFiles.map((file) => file.path)));
    }
  }, [allCollapsed, displayFiles]);

  const handleInsertLineRef = useCallback(
    (ref: string, meta: DiffLineReferenceMeta) => {
      setSelectedRef({ path: meta.path, range: { startLine: meta.startLine, endLine: meta.endLine } });
      insertComposerReference(ref);
      pushToast({ kind: 'info', title: `已插入引用 ${ref}` });
    },
    [insertComposerReference, pushToast]
  );

  const handleOpenFile = useCallback(
    (path: string) => {
      setRightPaneTab('files');
      void openProjectFile(path);
    },
    [openProjectFile, setRightPaneTab]
  );

  const runFileGitAction = useCallback(
    async (path: string, action: 'stage' | 'unstage' | 'discard') => {
      setBusyPath(path);
      try {
        if (action === 'stage') {
          await gitStage({ paths: [path] });
        } else if (action === 'unstage') {
          await gitUnstage({ paths: [path] });
        } else {
          const ok = await gitDiscard({ paths: [path] });
          if (ok) {
            setConfirmDiscardPath(null);
            pushToast({ kind: 'info', title: `已丢弃变更：${path}` });
          }
        }
      } finally {
        setBusyPath(null);
      }
    },
    [gitDiscard, gitStage, gitUnstage, pushToast]
  );

  const renderTreeNodes = (nodes: readonly FileTreeNode[], depth: number) =>
    nodes.map((node) => {
      if (node.kind === 'dir') {
        const isOpen = treeFilter.trim().length > 0 || !collapsedDirs.has(node.path);
        return (
          <div key={node.id}>
            <button
              type="button"
              onClick={() => toggleDir(node.path)}
              style={{ paddingLeft: 6 + depth * 12 }}
              className="flex w-full items-center gap-1 rounded-md py-1 pr-1.5 text-left text-[11px] text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              {isOpen ? (
                <ChevronDown className="h-3 w-3 shrink-0" />
              ) : (
                <ChevronRight className="h-3 w-3 shrink-0" />
              )}
              {isOpen ? (
                <FolderOpen className="h-3 w-3 shrink-0 text-[var(--accent)]" />
              ) : (
                <Folder className="h-3 w-3 shrink-0 text-[var(--accent)]" />
              )}
              <span title={node.path} className="min-w-0 flex-1 truncate font-mono">
                {node.name}
              </span>
              <span className="shrink-0 text-[10px] tabular-nums text-[var(--ink-faint)]">
                {node.fileCount}
              </span>
            </button>
            {isOpen && renderTreeNodes(node.children, depth + 1)}
          </div>
        );
      }
      const isSelected = (selectedDiffPath ?? displayFiles[0]?.path) === node.path;
      return (
        <button
          key={node.id}
          type="button"
          onClick={() => handleSelectTreeFile(node.path)}
          style={{ paddingLeft: 18 + depth * 12 }}
          title={node.oldPath ? `${node.oldPath} → ${node.path}` : node.path}
          className={`flex w-full items-center justify-between gap-1.5 rounded-md py-1 pr-1.5 text-left text-[11px] transition ${
            isSelected
              ? 'bg-[var(--bg-surface)] font-medium text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
              : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
          }`}
        >
          <span className="flex min-w-0 items-center gap-1.5">
            <span
              className={`inline-flex h-3.5 w-3.5 shrink-0 items-center justify-center rounded font-mono text-[9.5px] font-bold ${statusBadgeClass(node.status)}`}
            >
              {node.status}
            </span>
            <span className="truncate font-mono">{node.name}</span>
          </span>
          {(node.additions > 0 || node.deletions > 0) && (
            <span className="shrink-0 font-mono text-[9.5px] tabular-nums">
              <span className="text-[var(--ok)]">+{node.additions}</span>{' '}
              <span className="text-[var(--danger)]">-{node.deletions}</span>
            </span>
          )}
        </button>
      );
    });

  const canQuickWrite = !demoMode && !gitWritesUnsupported;
  const lazyRender = displayFiles.length > LAZY_FILE_THRESHOLD;

  const treePanel = treeVisible && displayFiles.length > 0 && (
    <div
      data-testid="diff-file-tree"
      className={
        isWidePane
          ? 'flex w-48 shrink-0 flex-col border-r border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/45'
          : 'flex max-h-40 shrink-0 flex-col border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/45'
      }
    >
      {displayFiles.length > 5 && (
        <div className="shrink-0 border-b border-[var(--border-subtle)] p-1.5">
          <div className="relative flex items-center">
            <Search className="pointer-events-none absolute left-2 h-3 w-3 text-[var(--ink-faint)]" />
            <input
              value={treeFilter}
              onChange={(e) => setTreeFilter(e.target.value)}
              {...filterIme.compositionProps}
              placeholder="筛选文件…"
              aria-label="Filter changed files"
              className="w-full rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] py-1 pr-6 pl-6 text-[11px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:outline-none"
            />
            {treeFilter && (
              <button
                type="button"
                onClick={() => setTreeFilter('')}
                aria-label="Clear file filter"
                className="absolute right-1.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
              >
                <X className="h-3 w-3" />
              </button>
            )}
          </div>
        </div>
      )}
      <div className="min-h-0 flex-1 space-y-0.5 overflow-y-auto p-1.5">
        {fileTree.length > 0 ? (
          renderTreeNodes(fileTree, 0)
        ) : (
          <div className="px-2 py-3 text-center text-[11px] text-[var(--ink-faint)]">
            无匹配文件
          </div>
        )}
      </div>
    </div>
  );

  return (
    <div
      tabIndex={-1}
      onKeyDown={handleRootKeyDown}
      data-testid="diff-inspector"
      className="flex h-full flex-col outline-none"
    >
      {/* Toolbar */}
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-1.5 border-b border-[var(--border-subtle)] px-2.5 py-2">
        <div className="flex items-center gap-1.5">
          <button
            type="button"
            onClick={() => setTreeToggleOverride(!treeVisible)}
            aria-label="Toggle changed files tree"
            aria-pressed={treeVisible}
            title={treeVisible ? '隐藏变更文件树' : '显示变更文件树'}
            className={`flex h-6 w-6 items-center justify-center rounded-md transition ${
              treeVisible
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
            }`}
          >
            <PanelLeft className="h-3.5 w-3.5" />
          </button>

          <div className="flex shrink-0 items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-0.5 text-[11px]">
            <button
              type="button"
              onClick={() => void setDiffStaged(false)}
              className={`shrink-0 whitespace-nowrap rounded-md px-2 py-0.5 font-medium transition ${
                !diffStaged
                  ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                  : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
              }`}
            >
              Unstaged{unstagedCount > 0 ? ` (${unstagedCount})` : ''}
            </button>
            <button
              type="button"
              onClick={() => void setDiffStaged(true)}
              className={`shrink-0 whitespace-nowrap rounded-md px-2 py-0.5 font-medium transition ${
                diffStaged
                  ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                  : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
              }`}
            >
              Staged{stagedCount > 0 ? ` (${stagedCount})` : ''}
            </button>
          </div>
        </div>

        <div className="flex items-center gap-1">
          {(totals.additions > 0 || totals.deletions > 0) && (
            <span className="mr-0.5 font-mono text-[10.5px] tabular-nums">
              <span className="text-[var(--ok)]">+{totals.additions}</span>{' '}
              <span className="text-[var(--danger)]">-{totals.deletions}</span>
            </span>
          )}

          {/* Hunk Navigation */}
          <div className="flex items-center rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-0.5">
            <button
              type="button"
              disabled={hunks.length === 0}
              onClick={() => stepHunk(-1)}
              aria-label="Prev hunk"
              title="Prev hunk ([)"
              className="flex h-6 w-5 items-center justify-center rounded text-[var(--ink-muted)] transition hover:text-[var(--ink-primary)] disabled:opacity-35"
            >
              <ChevronUp className="h-3.5 w-3.5" />
            </button>
            <span className="min-w-[2.4ch] px-0.5 text-center font-mono text-[10px] tabular-nums text-[var(--ink-muted)]">
              {hunks.length === 0 ? '0' : activeHunkIndex >= 0 ? `${activeHunkIndex + 1}/${hunks.length}` : `${hunks.length}`}
            </span>
            <button
              type="button"
              disabled={hunks.length === 0}
              onClick={() => stepHunk(1)}
              aria-label="Next hunk"
              title="Next hunk (])"
              className="flex h-6 w-5 items-center justify-center rounded text-[var(--ink-muted)] transition hover:text-[var(--ink-primary)] disabled:opacity-35"
            >
              <ChevronDown className="h-3.5 w-3.5" />
            </button>
          </div>

          <button
            type="button"
            onClick={() => setWrap((prev) => !prev)}
            aria-label="Toggle line wrap"
            aria-pressed={wrap}
            title={wrap ? '取消自动换行' : '开启自动换行'}
            className={`flex h-6 w-6 items-center justify-center rounded-md transition ${
              wrap
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
            }`}
          >
            <WrapText className="h-3.5 w-3.5" />
          </button>

          {displayFiles.length > 1 && (
            <button
              type="button"
              onClick={toggleAllFiles}
              aria-label={allCollapsed ? 'Expand all files' : 'Collapse all files'}
              title={allCollapsed ? '展开全部文件' : '折叠全部文件'}
              className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              {allCollapsed ? (
                <ChevronsUpDown className="h-3.5 w-3.5" />
              ) : (
                <ChevronsDownUp className="h-3.5 w-3.5" />
              )}
            </button>
          )}

          {isAutoUnified && (
            <span
              data-testid="auto-unified-badge"
              title={`当前差异区宽度小于 ${SPLIT_DIFF_MIN_WIDTH_PX}px，已自动切回单栏；加宽右侧栏后自动恢复分栏对比`}
              className="shrink-0 whitespace-nowrap rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--ink-muted)]"
            >
              窄栏单栏
            </span>
          )}

          <div className="flex shrink-0 items-center rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-0.5">
            <button
              type="button"
              onClick={() => setDiffViewMode('unified')}
              aria-label="Unified diff"
              aria-pressed={diffViewMode === 'unified'}
              title="Unified diff"
              className={`rounded p-0.5 transition ${
                diffViewMode === 'unified'
                  ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                  : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
              }`}
            >
              <Rows2 className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              onClick={() => setDiffViewMode('split')}
              aria-label="Split diff"
              aria-pressed={diffViewMode === 'split'}
              title={
                isAutoUnified
                  ? `加宽右侧栏（≥${SPLIT_DIFF_MIN_WIDTH_PX}px）以启用分栏对比`
                  : 'Side-by-side split diff'
              }
              className={`rounded p-0.5 transition ${
                diffViewMode === 'split'
                  ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                  : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
              }`}
            >
              <Columns2 className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      </div>

      {/* Truncated patch warning banner */}
      {gitDiffTruncated && (
        <div
          role="status"
          data-testid="diff-truncated-banner"
          className="flex shrink-0 items-center gap-2 border-b border-[var(--warn)]/30 bg-[var(--warn-soft)] px-3 py-1.5 text-[11px] text-[var(--warn)]"
        >
          <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
          <span>差异内容过大已被截断（git diff truncated），部分文件或变更行未完整显示。</span>
        </div>
      )}

      {/* Body */}
      {displayFiles.length === 0 ? (
        <div className="flex flex-1 flex-col items-center justify-center px-6 text-center text-[12.5px] text-[var(--ink-muted)]">
          <FileDiff className="mb-2 h-7 w-7 text-[var(--ink-faint)]" strokeWidth={1.5} />
          <p className="m-0 font-medium text-[var(--ink-secondary)]">工作区干净</p>
          <p className="mt-1 text-[11.5px] text-[var(--ink-faint)]">
            当前没有{diffStaged ? '已暂存（Staged）' : '未暂存（Unstaged）'}变更。
          </p>
        </div>
      ) : (
        <div className={`flex min-h-0 flex-1 ${isWidePane ? 'flex-row' : 'flex-col'}`}>
          {treePanel}
          <div
            ref={setScrollContainerNode}
            className="min-h-0 flex-1 space-y-2.5 overflow-y-auto bg-[var(--bg-shell)]/45 p-2.5"
          >
            {displayFiles.map((file, idx) => {
              const isUntracked = !diffStaged && (untrackedPaths.has(file.path) || file.status === '?');
              const isBusy = busyPath === file.path;
              const confirmingDiscard = confirmDiscardPath === file.path;
              const headerActions = canQuickWrite ? (
                confirmingDiscard ? (
                  <span className="inline-flex shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--danger)]/35 bg-[var(--danger-soft)] px-1.5 py-0.5 text-[10px]">
                    <span className="font-medium text-[var(--danger)]">丢弃?</span>
                    <button
                      type="button"
                      disabled={isBusy}
                      onClick={() => void runFileGitAction(file.path, 'discard')}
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
                  </span>
                ) : diffStaged ? (
                  <button
                    type="button"
                    disabled={isBusy}
                    onClick={() => void runFileGitAction(file.path, 'unstage')}
                    title="取消暂存 (Unstage)"
                    aria-label={`Unstage ${file.path}`}
                    className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-40"
                  >
                    <Minus className="h-3 w-3" />
                  </button>
                ) : (
                  <>
                    <button
                      type="button"
                      disabled={isBusy}
                      onClick={() => void runFileGitAction(file.path, 'stage')}
                      title="暂存文件 (Stage)"
                      aria-label={`Stage ${file.path}`}
                      className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--ok-soft)] hover:text-[var(--ok)] disabled:opacity-40"
                    >
                      <Plus className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      disabled={isBusy}
                      onClick={() => setConfirmDiscardPath(file.path)}
                      title="丢弃文件变更 (Discard)"
                      aria-label={`Discard ${file.path}`}
                      className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--danger-soft)] hover:text-[var(--danger)] disabled:opacity-40"
                    >
                      <Undo2 className="h-3 w-3" />
                    </button>
                  </>
                )
              ) : undefined;

              return (
                <DiffFileViewer
                  key={`${diffStaged ? 's' : 'u'}:${file.path}`}
                  cardId={fileCardAnchorId(idx)}
                  file={file}
                  fileIndex={idx}
                  mode={diffViewMode}
                  wrap={wrap}
                  isUntracked={isUntracked}
                  selectedRange={selectedRef?.path === file.path ? selectedRef.range : null}
                  onInsertLineRef={handleInsertLineRef}
                  collapsed={collapsedFiles.has(file.path)}
                  onToggleCollapse={() => toggleFile(file.path)}
                  containerWidth={viewportWidth}
                  lazy={lazyRender}
                  observerRoot={scrollRoot}
                  activeHunkId={activeHunkId}
                  headerActions={headerActions}
                  onOpenFile={handleOpenFile}
                  isSelected={selectedDiffPath === file.path}
                />
              );
            })}
            <div
              data-testid="diff-shortcut-hint"
              title="点击行号插入 @path:L行号，Shift+点击选择行范围，焦点在面板内时按 [ / ] 跳转 hunk"
              className="truncate px-2 pb-1 text-center text-[10.5px] text-[var(--ink-faint)]"
            >
              点击行号引用 · Shift 选范围 · <kbd className="font-mono text-[10px]">[ ]</kbd> 跳 hunk
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
