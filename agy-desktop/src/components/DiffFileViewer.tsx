import { memo, useCallback, useEffect, useMemo, useRef, useState, type MouseEvent, type ReactNode } from 'react';
import {
  Check,
  ChevronDown,
  ChevronRight,
  Columns2,
  Copy,
  ExternalLink,
  FileWarning,
  Loader2,
  Minus,
  Plus,
  Rows2,
  Undo2,
} from 'lucide-react';
import { normalizeChangeStatus, type FileChangeStatus } from '../lib/fileTreeBuilder';
import { computeHunkWordDiffs, type DiffSpan } from '../lib/wordDiff';
import type { DiffHunk, DiffLine, GitDiffFile } from '../types/models';
import { buildSplitDiffRows, type SplitDiffRow } from '../utils/diffParser';
import { detectLanguageFromPath, tokenizeCode } from '../utils/syntax';

export const SPLIT_DIFF_MIN_WIDTH_PX = 580;
const NARROW_HEADER_WIDTH_PX = 400;

export type DiffViewMode = 'unified' | 'split';

export interface DiffLineRange {
  startLine: number;
  endLine: number;
}

export interface DiffLineReferenceMeta {
  path: string;
  startLine: number;
  endLine: number;
}

/**
 * Clean swappable seam for file-level diff rendering (allows plugging in a
 * grammar/worker engine later without changing Inspector consumers).
 */
export interface DiffFileViewerProps {
  file: GitDiffFile;
  mode: DiffViewMode;
  wrap?: boolean;
  isUntracked?: boolean;
  selectedRange?: DiffLineRange | null;
  onInsertLineRef?: (ref: string, meta: DiffLineReferenceMeta) => void;
  collapsed?: boolean;
  onToggleCollapse?: () => void;
  showHeader?: boolean;
  /** Optional inline Unified/Split switch in the card header for standalone use. */
  onModeChange?: (mode: DiffViewMode) => void;
  /** Externally observed viewport width in px (falls back to internal ResizeObserver when omitted). */
  containerWidth?: number | null;
  /** Lazy-mount patch body via IntersectionObserver (`rootMargin: 600px`). */
  lazy?: boolean;
  observerRoot?: Element | null;
  /** Fold huge per-file diffs beyond this many lines until expanded. */
  maxInitialLines?: number;
  fileIndex?: number;
  activeHunkId?: string | null;
  /** Working-tree-only inline git actions (omit for commit/checkpoint previews). */
  onStageFile?: (path: string) => void | Promise<void | boolean>;
  onUnstageFile?: (path: string) => void | Promise<void | boolean>;
  onDiscardFile?: (path: string) => void | boolean | Promise<void | boolean>;
  /** Disables inline file git actions and shows a compact spinner while in flight. */
  actionBusy?: boolean;
  headerActions?: ReactNode;
  onOpenFile?: (path: string) => void;
  cardId?: string;
  isSelected?: boolean;
}

export const DEFAULT_MAX_INITIAL_LINES = 600;

const BINARY_PATCH_RE = /^(?:Binary files .+ differ|GIT binary patch)$/m;

export function isBinaryDiffFile(file: GitDiffFile): boolean {
  return file.hunks.length === 0 && BINARY_PATCH_RE.test(file.rawPatch);
}

export function statusBadgeClass(status: FileChangeStatus): string {
  switch (status) {
    case 'A':
      return 'bg-[var(--ok-soft)] text-[var(--ok)]';
    case 'D':
      return 'bg-[var(--danger-soft)] text-[var(--danger)]';
    case 'R':
      return 'bg-[var(--accent-soft)] text-[var(--accent-ink)]';
    case '?':
      return 'bg-[var(--ok-soft)] text-[var(--ok)] ring-1 ring-inset ring-[var(--ok)]/30';
    default:
      return 'bg-[var(--warn-soft)] text-[var(--warn)]';
  }
}

export function formatLineReference(path: string, startLine: number, endLine: number): string {
  const low = Math.min(startLine, endLine);
  const high = Math.max(startLine, endLine);
  return low === high ? `@${path}:L${low}` : `@${path}:L${low}-L${high}`;
}

export function splitFilePath(filePath: string): { dir: string; base: string } {
  const slashIdx = Math.max(filePath.lastIndexOf('/'), filePath.lastIndexOf('\\'));
  if (slashIdx < 0) {
    return { dir: '', base: filePath };
  }
  return {
    dir: filePath.slice(0, slashIdx + 1),
    base: filePath.slice(slashIdx + 1),
  };
}

type SplitSegment =
  | { kind: 'header'; text: string; isPrimary: boolean; key: number }
  | { kind: 'rows'; items: SplitDiffRow[]; key: number };

function groupSplitRows(rows: readonly SplitDiffRow[]): SplitSegment[] {
  const segments: SplitSegment[] = [];
  let sawPrimary = false;
  let buf: SplitDiffRow[] = [];
  let bufKey = 0;

  const flush = () => {
    if (buf.length === 0) return;
    segments.push({ kind: 'rows', items: buf, key: bufKey });
    buf = [];
  };

  rows.forEach((row, idx) => {
    if (row.isHeader) {
      flush();
      const text = row.headerText ?? '';
      const isPrimary = !sawPrimary && text.startsWith('@@ ');
      if (isPrimary) sawPrimary = true;
      segments.push({ kind: 'header', text, isPrimary, key: idx });
    } else {
      if (buf.length === 0) bufKey = idx;
      buf.push(row);
    }
  });
  flush();
  return segments;
}

export const SyntaxLine = memo(function SyntaxLine({
  code,
  language,
}: {
  code: string;
  language: string;
}) {
  const tokens = useMemo(() => tokenizeCode(code, language), [code, language]);
  return (
    <>
      {tokens.map((t, i) =>
        t.className ? (
          <span key={i} className={t.className}>
            {t.text}
          </span>
        ) : (
          t.text
        )
      )}
    </>
  );
});

function DiffCodeContent({
  code,
  language,
  spans,
  tone,
}: {
  code: string;
  language: string;
  spans?: DiffSpan[];
  tone: 'add' | 'delete' | 'context';
}) {
  if (!spans || spans.length === 0 || tone === 'context') {
    return <SyntaxLine code={code} language={language} />;
  }
  const markClass =
    tone === 'add'
      ? 'rounded-[2px] bg-[var(--ok)]/28 text-inherit'
      : 'rounded-[2px] bg-[var(--danger)]/28 text-inherit';
  return (
    <>
      {spans.map((span, idx) =>
        span.changed ? (
          <mark key={idx} data-word-changed="true" className={markClass}>
            <SyntaxLine code={span.text} language={language} />
          </mark>
        ) : (
          <SyntaxLine key={idx} code={span.text} language={language} />
        )
      )}
    </>
  );
}

function getReferenceLineNumber(line: DiffLine | null): number | null {
  if (!line || line.type === 'header') return null;
  if (line.type === 'delete') return line.oldLineNumber;
  return line.newLineNumber ?? line.oldLineNumber;
}

function isLineInRange(lineNum: number | null, range: DiffLineRange | null): boolean {
  if (lineNum === null || !range) return false;
  return lineNum >= range.startLine && lineNum <= range.endLine;
}

function truncateHunksByLineLimit(
  hunks: readonly DiffHunk[],
  limit: number
): { visibleHunks: DiffHunk[]; totalLines: number; truncated: boolean } {
  let totalLines = 0;
  for (const hunk of hunks) {
    totalLines += hunk.lines.length;
  }
  if (totalLines <= limit) {
    return { visibleHunks: hunks as DiffHunk[], totalLines, truncated: false };
  }
  const visibleHunks: DiffHunk[] = [];
  let remaining = limit;
  for (const hunk of hunks) {
    if (remaining <= 0) break;
    if (hunk.lines.length <= remaining) {
      visibleHunks.push(hunk);
      remaining -= hunk.lines.length;
    } else {
      visibleHunks.push({ header: hunk.header, lines: hunk.lines.slice(0, remaining) });
      remaining = 0;
    }
  }
  return { visibleHunks, totalLines, truncated: true };
}

export const DiffFileViewer = memo(function DiffFileViewer({
  file,
  mode,
  wrap = false,
  isUntracked = false,
  selectedRange = null,
  onInsertLineRef,
  collapsed: controlledCollapsed,
  onToggleCollapse,
  showHeader = true,
  onModeChange,
  containerWidth,
  lazy = false,
  observerRoot = null,
  maxInitialLines = DEFAULT_MAX_INITIAL_LINES,
  fileIndex = 0,
  activeHunkId = null,
  onStageFile,
  onUnstageFile,
  onDiscardFile,
  actionBusy = false,
  headerActions,
  onOpenFile,
  cardId,
  isSelected = false,
}: DiffFileViewerProps) {
  const [internalCollapsed, setInternalCollapsed] = useState(false);
  const collapsed = controlledCollapsed ?? internalCollapsed;
  const toggleCollapse = useCallback(() => {
    if (onToggleCollapse) {
      onToggleCollapse();
    } else {
      setInternalCollapsed((prev) => !prev);
    }
  }, [onToggleCollapse]);

  const cardRef = useRef<HTMLElement>(null);
  const canObserve = typeof IntersectionObserver !== 'undefined';
  const [observedWidth, setObservedWidth] = useState<number | null>(null);
  const [hasEnteredViewport, setHasEnteredViewport] = useState(() => !lazy || !canObserve || isSelected);
  const [showAllLines, setShowAllLines] = useState(false);
  const [copiedPath, setCopiedPath] = useState(false);
  const [confirmingDiscard, setConfirmingDiscard] = useState(false);
  const cancelDiscardBtnRef = useRef<HTMLButtonElement>(null);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const anchorLineRef = useRef<number | null>(null);
  const [localRange, setLocalRange] = useState<DiffLineRange | null>(null);

  useEffect(() => {
    anchorLineRef.current = null;
    setLocalRange(null);
    setShowAllLines(false);
    setConfirmingDiscard(false);
  }, [file.path]);

  useEffect(() => {
    if (!onDiscardFile) {
      setConfirmingDiscard(false);
    }
  }, [onDiscardFile]);

  useEffect(() => {
    if (confirmingDiscard) {
      cancelDiscardBtnRef.current?.focus();
    }
  }, [confirmingDiscard]);

  useEffect(() => {
    if (!lazy || !canObserve || isSelected) {
      setHasEnteredViewport(true);
    }
  }, [lazy, canObserve, isSelected]);

  useEffect(() => {
    if (activeHunkId && activeHunkId.startsWith(`${fileIndex}:`)) {
      setHasEnteredViewport(true);
      setShowAllLines(true);
    }
  }, [activeHunkId, fileIndex]);

  useEffect(() => {
    if (containerWidth !== undefined) return;
    const node = cardRef.current;
    if (!node) return;
    const updateWidth = (raw: number) => {
      if (raw > 0) setObservedWidth((prev) => (prev === Math.round(raw) ? prev : Math.round(raw)));
    };
    updateWidth(node.getBoundingClientRect().width);
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver((entries) => {
      for (const entry of entries) {
        updateWidth(entry.contentRect.width);
      }
    });
    observer.observe(node);
    return () => observer.disconnect();
  }, [containerWidth]);

  useEffect(() => {
    if (!lazy || hasEnteredViewport || collapsed || !canObserve) return;
    const node = cardRef.current;
    if (!node) return;
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) {
          setHasEnteredViewport(true);
          observer.disconnect();
        }
      },
      { root: observerRoot, rootMargin: '600px 0px' }
    );
    observer.observe(node);
    return () => observer.disconnect();
  }, [lazy, hasEnteredViewport, collapsed, canObserve, observerRoot]);

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) {
        clearTimeout(copyTimerRef.current);
      }
    };
  }, []);

  const handleCopyPath = useCallback(async () => {
    try {
      await navigator.clipboard.writeText(file.path);
      setCopiedPath(true);
      if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current);
      copyTimerRef.current = setTimeout(() => {
        copyTimerRef.current = null;
        setCopiedPath(false);
      }, 1500);
    } catch {
      // Clipboard unavailable in restricted WebView context
    }
  }, [file.path]);

  const handleLineClick = useCallback(
    (lineNum: number, event: MouseEvent<HTMLButtonElement>) => {
      if (!onInsertLineRef) return;
      const anchor = event.shiftKey && anchorLineRef.current !== null ? anchorLineRef.current : lineNum;
      const startLine = Math.min(anchor, lineNum);
      const endLine = Math.max(anchor, lineNum);
      if (!event.shiftKey || anchorLineRef.current === null) {
        anchorLineRef.current = lineNum;
      }
      setLocalRange({ startLine, endLine });
      onInsertLineRef(formatLineReference(file.path, startLine, endLine), {
        path: file.path,
        startLine,
        endLine,
      });
    },
    [file.path, onInsertLineRef]
  );

  const effectiveWidth =
    containerWidth !== undefined
      ? typeof containerWidth === 'number' && containerWidth > 0
        ? containerWidth
        : null
      : observedWidth;
  const autoUnified =
    mode === 'split' && effectiveWidth !== null && effectiveWidth < SPLIT_DIFF_MIN_WIDTH_PX;
  const effectiveMode: DiffViewMode = autoUnified ? 'unified' : mode;
  const isNarrowHeader = effectiveWidth !== null && effectiveWidth < NARROW_HEADER_WIDTH_PX;
  const { dir: fileDir, base: fileBase } = useMemo(() => splitFilePath(file.path), [file.path]);
  const oldBase = useMemo(
    () => (file.oldPath ? splitFilePath(file.oldPath).base : null),
    [file.oldPath]
  );
  const fullPathTitle = file.oldPath ? `${file.oldPath} → ${file.path}` : file.path;

  const untracked = isUntracked || normalizeChangeStatus(file.status) === '?';
  const badge = normalizeChangeStatus(file.status, untracked ? 'untracked' : undefined);
  const binary = isBinaryDiffFile(file);
  const lang = detectLanguageFromPath(file.path);
  const activeRange = selectedRange ?? localRange;

  const { visibleHunks, totalLines, truncated: linesFolded } = useMemo(
    () =>
      showAllLines
        ? {
            visibleHunks: file.hunks,
            totalLines: file.hunks.reduce((sum, h) => sum + h.lines.length, 0),
            truncated: false,
          }
        : truncateHunksByLineLimit(file.hunks, maxInitialLines),
    [file.hunks, maxInitialLines, showAllLines]
  );

  const wordDiffMaps = useMemo(() => {
    if (collapsed || !hasEnteredViewport || binary) return [];
    return visibleHunks.map((hunk) => computeHunkWordDiffs(hunk));
  }, [visibleHunks, collapsed, hasEnteredViewport, binary]);

  const estimatedHeight = Math.min(480, Math.max(72, totalLines * 19));

  const renderLineGutterButton = (lineNum: number | null, label: string, widthClass = 'w-9') => {
    if (lineNum === null) {
      return (
        <span
          aria-hidden="true"
          className={`${widthClass} shrink-0 select-none pr-1.5 text-right text-[10px] tabular-nums text-[var(--ink-faint)]`}
        />
      );
    }
    if (!onInsertLineRef) {
      return (
        <span
          data-diff-line={lineNum}
          className={`${widthClass} shrink-0 select-none pr-1.5 text-right text-[10px] tabular-nums text-[var(--ink-faint)]`}
        >
          {lineNum}
        </span>
      );
    }
    return (
      <button
        type="button"
        data-diff-line={lineNum}
        onClick={(e) => handleLineClick(lineNum, e)}
        title={`点击插入 @${file.path}:L${lineNum}（Shift+点击选择行范围）`}
        aria-label={label}
        className={`group/gutter relative flex ${widthClass} shrink-0 cursor-pointer select-none items-center justify-end pr-1.5 text-right text-[10px] tabular-nums text-[var(--ink-faint)] transition hover:bg-[var(--accent-soft)] hover:text-[var(--accent-ink)]`}
      >
        <Plus
          aria-hidden="true"
          className="absolute left-0.5 h-2.5 w-2.5 text-[var(--accent-ink)] opacity-0 transition group-hover/line:opacity-100 group-focus-visible/gutter:opacity-100"
          strokeWidth={2.5}
        />
        <span>{lineNum}</span>
      </button>
    );
  };

  const handleConfirmDiscard = useCallback(
    async (event: MouseEvent<HTMLButtonElement>) => {
      event.stopPropagation();
      if (!onDiscardFile || actionBusy) return;
      const result = await onDiscardFile(file.path);
      if (result !== false) {
        setConfirmingDiscard(false);
      }
    },
    [actionBusy, file.path, onDiscardFile]
  );

  const inlineGitActions =
    onStageFile || onUnstageFile || onDiscardFile ? (
      confirmingDiscard && onDiscardFile ? (
        <span
          role="group"
          aria-label={`Confirm discard ${file.path}`}
          onClick={(e) => e.stopPropagation()}
          onKeyDown={(e) => {
            if (e.key === 'Escape') {
              e.stopPropagation();
              setConfirmingDiscard(false);
            }
          }}
          className="inline-flex shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--danger)]/35 bg-[var(--danger-soft)] px-1.5 py-0.5 text-[10px]"
        >
          <span className="font-medium text-[var(--danger)]">放弃?</span>
          <button
            type="button"
            disabled={actionBusy}
            onClick={(e) => void handleConfirmDiscard(e)}
            title="确认放弃文件变更"
            className="inline-flex shrink-0 items-center gap-0.5 whitespace-nowrap rounded bg-[var(--danger)] px-1.5 py-0.5 font-medium text-white transition hover:opacity-90 disabled:opacity-50"
          >
            {actionBusy && <Loader2 className="h-2.5 w-2.5 shrink-0 animate-spin" />}
            <span>确认</span>
          </button>
          <button
            ref={cancelDiscardBtnRef}
            type="button"
            disabled={actionBusy}
            onClick={(e) => {
              e.stopPropagation();
              setConfirmingDiscard(false);
            }}
            title="取消放弃"
            className="shrink-0 whitespace-nowrap rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] transition hover:text-[var(--ink-primary)] disabled:opacity-50"
          >
            取消
          </button>
        </span>
      ) : (
        <div
          onClick={(e) => e.stopPropagation()}
          className="flex shrink-0 items-center gap-1"
        >
          {onUnstageFile && (
            <button
              type="button"
              disabled={actionBusy}
              onClick={(e) => {
                e.stopPropagation();
                void onUnstageFile(file.path);
              }}
              title="取消暂存 (Unstage)"
              aria-label={`Unstage ${file.path}`}
              className={
                isNarrowHeader
                  ? 'flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-40'
                  : 'inline-flex h-6 shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 text-[10.5px] font-medium text-[var(--ink-secondary)] transition hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)] disabled:opacity-40'
              }
            >
              {actionBusy ? (
                <Loader2 className="h-3 w-3 shrink-0 animate-spin" />
              ) : (
                <Minus className="h-3 w-3 shrink-0" />
              )}
              {!isNarrowHeader && <span>取消暂存</span>}
            </button>
          )}
          {onStageFile && (
            <button
              type="button"
              disabled={actionBusy}
              onClick={(e) => {
                e.stopPropagation();
                void onStageFile(file.path);
              }}
              title="暂存文件 (Stage)"
              aria-label={`Stage ${file.path}`}
              className={
                isNarrowHeader
                  ? 'flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--ok-soft)] hover:text-[var(--ok)] disabled:opacity-40'
                  : 'inline-flex h-6 shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 text-[10.5px] font-medium text-[var(--ink-secondary)] transition hover:border-[var(--ok)]/40 hover:bg-[var(--ok-soft)] hover:text-[var(--ok)] disabled:opacity-40'
              }
            >
              {actionBusy ? (
                <Loader2 className="h-3 w-3 shrink-0 animate-spin" />
              ) : (
                <Plus className="h-3 w-3 shrink-0" />
              )}
              {!isNarrowHeader && <span>暂存</span>}
            </button>
          )}
          {onDiscardFile && (
            <button
              type="button"
              disabled={actionBusy}
              onClick={(e) => {
                e.stopPropagation();
                setConfirmingDiscard(true);
              }}
              title="放弃文件变更 (Discard)"
              aria-label={`Discard ${file.path}`}
              className={
                isNarrowHeader
                  ? 'flex h-6 w-6 shrink-0 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--danger-soft)] hover:text-[var(--danger)] disabled:opacity-40'
                  : 'inline-flex h-6 shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 text-[10.5px] font-medium text-[var(--ink-secondary)] transition hover:border-[var(--danger)]/40 hover:bg-[var(--danger-soft)] hover:text-[var(--danger)] disabled:opacity-40'
              }
            >
              <Undo2 className="h-3 w-3 shrink-0" />
              {!isNarrowHeader && <span>放弃</span>}
            </button>
          )}
        </div>
      )
    ) : null;

  return (
    <section
      ref={cardRef}
      id={cardId}
      data-testid="diff-file-card"
      data-file-path={file.path}
      data-diff-mode={effectiveMode}
      data-requested-diff-mode={mode}
      data-auto-unified={autoUnified ? 'true' : undefined}
      className={`overflow-hidden rounded-xl border bg-[var(--bg-canvas)] transition ${
        isSelected
          ? 'border-[var(--accent)]/55 shadow-[var(--shadow-card)]'
          : 'border-[var(--border-card)]'
      }`}
    >
      {showHeader && (
        <div className="group/card-header sticky top-0 z-10 flex items-center justify-between gap-1.5 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5">
          <div className="flex min-w-0 flex-1 items-center gap-1.5">
            <button
              type="button"
              onClick={toggleCollapse}
              aria-expanded={!collapsed}
              aria-label={`Toggle diff for ${file.path}`}
              title={fullPathTitle}
              className="flex min-w-0 flex-1 items-center gap-1.5 text-left"
            >
              {collapsed ? (
                <ChevronRight className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
              ) : (
                <ChevronDown className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
              )}
              <span
                className={`inline-flex h-4 w-4 shrink-0 items-center justify-center rounded font-mono text-[10px] font-bold ${statusBadgeClass(badge)}`}
              >
                {badge}
              </span>
              <span className="flex min-w-0 flex-1 items-baseline overflow-hidden font-mono text-[11.5px]">
                {!isNarrowHeader && oldBase && oldBase !== fileBase && (
                  <span className="mr-1 min-w-0 shrink truncate text-[10.5px] font-normal text-[var(--ink-faint)]">
                    {oldBase} →
                  </span>
                )}
                {!isNarrowHeader && fileDir && (
                  <span className="min-w-0 shrink truncate text-[10.5px] font-normal text-[var(--ink-muted)]">
                    {fileDir}
                  </span>
                )}
                <span className="max-w-full shrink-0 truncate font-medium text-[var(--ink-primary)]">
                  {fileBase}
                </span>
              </span>
            </button>
            {untracked && (
              <span
                data-testid="untracked-badge"
                title="Untracked new file"
                className="shrink-0 whitespace-nowrap rounded-full border border-[var(--ok)]/30 bg-[var(--ok-soft)] px-1.5 py-0.5 text-[9.5px] font-semibold leading-none text-[var(--ok)]"
              >
                {isNarrowHeader ? '新' : 'Untracked'}
              </span>
            )}
          </div>

          <div className="flex shrink-0 items-center gap-1">
            {(file.additions > 0 || file.deletions > 0) && (
              <span className="mr-0.5 shrink-0 whitespace-nowrap font-mono text-[10.5px] tabular-nums">
                <span className="text-[var(--ok)]">+{file.additions}</span>{' '}
                <span className="text-[var(--danger)]">-{file.deletions}</span>
              </span>
            )}
            {autoUnified && containerWidth === undefined && (
              <span
                data-testid="auto-unified-badge"
                title={`当前宽度小于 ${SPLIT_DIFF_MIN_WIDTH_PX}px，已自动切换为单栏；加宽后恢复分栏对比`}
                className="shrink-0 whitespace-nowrap rounded border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 text-[9.5px] font-medium text-[var(--ink-muted)]"
              >
                窄栏单栏
              </span>
            )}
            {onModeChange && (
              <div className="flex shrink-0 items-center rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-0.5">
                <button
                  type="button"
                  onClick={() => onModeChange('unified')}
                  aria-label="Unified diff"
                  aria-pressed={mode === 'unified'}
                  title="Unified"
                  className={`rounded p-0.5 transition ${
                    mode === 'unified'
                      ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                      : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
                  }`}
                >
                  <Rows2 className="h-3 w-3" />
                </button>
                <button
                  type="button"
                  onClick={() => onModeChange('split')}
                  aria-label="Split diff"
                  aria-pressed={mode === 'split'}
                  title={autoUnified ? `加宽右侧栏（≥${SPLIT_DIFF_MIN_WIDTH_PX}px）以启用分栏对比` : 'Split'}
                  className={`rounded p-0.5 transition ${
                    mode === 'split'
                      ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                      : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
                  }`}
                >
                  <Columns2 className="h-3 w-3" />
                </button>
              </div>
            )}
            {inlineGitActions}
            {headerActions}
            <button
              type="button"
              onClick={() => void handleCopyPath()}
              aria-label={`Copy path ${file.path}`}
              title={copiedPath ? '已复制路径' : '复制路径'}
              className={`h-6 w-6 shrink-0 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] ${
                isNarrowHeader
                  ? 'hidden group-hover/card-header:flex group-focus-within/card-header:flex'
                  : 'flex'
              }`}
            >
              {copiedPath ? (
                <Check className="h-3 w-3 text-[var(--ok)]" />
              ) : (
                <Copy className="h-3 w-3" />
              )}
            </button>
            {onOpenFile && badge !== 'D' && (
              <button
                type="button"
                onClick={() => onOpenFile(file.path)}
                aria-label={`Open ${file.path}`}
                title="在 Files 中打开预览"
                className={`h-6 w-6 shrink-0 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] ${
                  isNarrowHeader
                    ? 'hidden group-hover/card-header:flex group-focus-within/card-header:flex'
                    : 'flex'
                }`}
              >
                <ExternalLink className="h-3 w-3" />
              </button>
            )}
          </div>
        </div>
      )}

      {!collapsed && (
        <>
          {!hasEnteredViewport ? (
            <div
              data-testid="diff-lazy-placeholder"
              style={{ height: estimatedHeight }}
              className="flex items-center justify-center bg-[var(--bg-canvas)] text-[11px] text-[var(--ink-faint)]"
            >
              滚动到此处以渲染 {totalLines} 行差异…
            </div>
          ) : binary ? (
            <div
              data-testid="diff-binary-card"
              className="flex items-center justify-between gap-3 bg-[var(--bg-surface-subtle)]/40 px-3.5 py-4 text-[12px] text-[var(--ink-muted)]"
            >
              <span className="flex items-center gap-2">
                <FileWarning className="h-4 w-4 shrink-0 text-[var(--ink-faint)]" />
                <span>二进制文件差异不支持行内预览。</span>
              </span>
              {onOpenFile && badge !== 'D' && (
                <button
                  type="button"
                  onClick={() => onOpenFile(file.path)}
                  className="shrink-0 rounded-md border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2 py-1 text-[11px] font-medium text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]"
                >
                  查看文件信息
                </button>
              )}
            </div>
          ) : visibleHunks.length === 0 ? (
            <div className="px-3.5 py-3.5 text-[11.5px] text-[var(--ink-muted)]">
              {untracked
                ? '未跟踪的新文件 — 点击右上角打开预览，或暂存后查看完整 diff。'
                : badge === 'R'
                  ? `文件已重命名（${file.oldPath ?? ''} → ${file.path}），无文本内容改动。`
                  : '无文本行差异（可能是权限变更或空文件）。'}
            </div>
          ) : effectiveMode === 'split' ? (
            <div className="w-full min-w-0 font-mono text-[11.5px] leading-[21px]">
              {visibleHunks.map((hunk, hIdx) => {
                const segments = groupSplitRows(buildSplitDiffRows(hunk));
                const wordMap = wordDiffMaps[hIdx];
                const hunkId = `${fileIndex}:${hIdx}`;
                const isHunkActive = activeHunkId === hunkId;
                return (
                  <div key={hIdx}>
                    {segments.map((seg) => {
                      if (seg.kind === 'header') {
                        return (
                          <div
                            key={seg.key}
                            data-hunk-anchor={seg.isPrimary ? hunkId : undefined}
                            className={`overflow-x-auto whitespace-pre border-y border-[var(--border-subtle)] px-2.5 py-1 text-[10.5px] leading-[1.45] ${
                              seg.isPrimary && isHunkActive
                                ? 'border-l-2 border-l-[var(--accent)] bg-[var(--accent-soft)] font-semibold text-[var(--accent-ink)]'
                                : 'bg-[var(--bg-surface-subtle)]/85 text-[var(--accent-ink)]'
                            }`}
                          >
                            {seg.text}
                          </div>
                        );
                      }

                      if (wrap) {
                        return (
                          <div key={seg.key}>
                            {seg.items.map((row, rIdx) => {
                              const leftNum = row.left?.oldLineNumber ?? null;
                              const rightNum = row.right?.newLineNumber ?? null;
                              const leftSelected =
                                row.left?.type === 'delete' && isLineInRange(leftNum, activeRange);
                              const rightSelected = isLineInRange(rightNum, activeRange);
                              const leftAria =
                                leftNum === null
                                  ? ''
                                  : row.left?.type === 'delete'
                                    ? `Reference ${file.path} line ${leftNum}`
                                    : `Reference ${file.path} old line ${leftNum}`;
                              return (
                                <div
                                  key={rIdx}
                                  data-testid="split-diff-row"
                                  className="grid w-full min-w-0 grid-cols-2 border-b border-[var(--border-subtle)]/35 last:border-b-0"
                                >
                                  <div
                                    className={`group/line flex min-w-0 border-r border-[var(--border-subtle)] pr-2 ${
                                      leftSelected
                                        ? 'bg-[var(--accent-soft)] text-[var(--ink-primary)] ring-1 ring-inset ring-[var(--accent)]/35'
                                        : row.left?.type === 'delete'
                                          ? 'bg-[var(--diff-del-bg)] text-[var(--diff-del-ink)]'
                                          : row.left
                                            ? 'text-[var(--ink-secondary)]'
                                            : 'bg-[var(--bg-surface-subtle)]/35'
                                    }`}
                                  >
                                    {renderLineGutterButton(leftNum, leftAria)}
                                    <span className="min-w-0 flex-1 whitespace-pre-wrap break-all py-0.5 leading-[1.52]">
                                      {row.left ? (
                                        <DiffCodeContent
                                          code={row.left.content}
                                          language={lang}
                                          spans={wordMap?.get(row.left)}
                                          tone={row.left.type === 'delete' ? 'delete' : 'context'}
                                        />
                                      ) : (
                                        ''
                                      )}
                                    </span>
                                  </div>
                                  <div
                                    className={`group/line flex min-w-0 pr-2 ${
                                      rightSelected
                                        ? 'bg-[var(--accent-soft)] text-[var(--ink-primary)] ring-1 ring-inset ring-[var(--accent)]/35'
                                        : row.right?.type === 'add'
                                          ? 'bg-[var(--diff-add-bg)] text-[var(--diff-add-ink)]'
                                          : row.right
                                            ? 'text-[var(--ink-secondary)]'
                                            : 'bg-[var(--bg-surface-subtle)]/35'
                                    }`}
                                  >
                                    {renderLineGutterButton(
                                      rightNum,
                                      rightNum !== null ? `Reference ${file.path} line ${rightNum}` : ''
                                    )}
                                    <span className="min-w-0 flex-1 whitespace-pre-wrap break-all py-0.5 leading-[1.52]">
                                      {row.right ? (
                                        <DiffCodeContent
                                          code={row.right.content}
                                          language={lang}
                                          spans={wordMap?.get(row.right)}
                                          tone={row.right.type === 'add' ? 'add' : 'context'}
                                        />
                                      ) : (
                                        ''
                                      )}
                                    </span>
                                  </div>
                                </div>
                              );
                            })}
                          </div>
                        );
                      }

                      return (
                        <div
                          key={seg.key}
                          className="grid w-full min-w-0 grid-cols-2 border-b border-[var(--border-subtle)]/35 last:border-b-0"
                        >
                          <div className="min-w-0 overflow-x-auto border-r border-[var(--border-subtle)]">
                            <div className="min-w-max">
                              {seg.items.map((row, rIdx) => {
                                const leftNum = row.left?.oldLineNumber ?? null;
                                const leftSelected =
                                  row.left?.type === 'delete' && isLineInRange(leftNum, activeRange);
                                const leftAria =
                                  leftNum === null
                                    ? ''
                                    : row.left?.type === 'delete'
                                      ? `Reference ${file.path} line ${leftNum}`
                                      : `Reference ${file.path} old line ${leftNum}`;
                                return (
                                  <div
                                    key={rIdx}
                                    className={`group/line flex h-[21px] items-center border-b border-[var(--border-subtle)]/25 pr-2 last:border-b-0 ${
                                      leftSelected
                                        ? 'bg-[var(--accent-soft)] text-[var(--ink-primary)] ring-1 ring-inset ring-[var(--accent)]/35'
                                        : row.left?.type === 'delete'
                                          ? 'bg-[var(--diff-del-bg)] text-[var(--diff-del-ink)]'
                                          : row.left
                                            ? 'text-[var(--ink-secondary)]'
                                            : 'bg-[var(--bg-surface-subtle)]/35'
                                    }`}
                                  >
                                    {renderLineGutterButton(leftNum, leftAria)}
                                    <span className="whitespace-pre">
                                      {row.left ? (
                                        <DiffCodeContent
                                          code={row.left.content}
                                          language={lang}
                                          spans={wordMap?.get(row.left)}
                                          tone={row.left.type === 'delete' ? 'delete' : 'context'}
                                        />
                                      ) : (
                                        ''
                                      )}
                                    </span>
                                  </div>
                                );
                              })}
                            </div>
                          </div>
                          <div className="min-w-0 overflow-x-auto">
                            <div className="min-w-max">
                              {seg.items.map((row, rIdx) => {
                                const rightNum = row.right?.newLineNumber ?? null;
                                const rightSelected = isLineInRange(rightNum, activeRange);
                                return (
                                  <div
                                    key={rIdx}
                                    data-testid="split-diff-row"
                                    className={`group/line flex h-[21px] items-center border-b border-[var(--border-subtle)]/25 pr-2 last:border-b-0 ${
                                      rightSelected
                                        ? 'bg-[var(--accent-soft)] text-[var(--ink-primary)] ring-1 ring-inset ring-[var(--accent)]/35'
                                        : row.right?.type === 'add'
                                          ? 'bg-[var(--diff-add-bg)] text-[var(--diff-add-ink)]'
                                          : row.right
                                            ? 'text-[var(--ink-secondary)]'
                                            : 'bg-[var(--bg-surface-subtle)]/35'
                                    }`}
                                  >
                                    {renderLineGutterButton(
                                      rightNum,
                                      rightNum !== null ? `Reference ${file.path} line ${rightNum}` : ''
                                    )}
                                    <span className="whitespace-pre">
                                      {row.right ? (
                                        <DiffCodeContent
                                          code={row.right.content}
                                          language={lang}
                                          spans={wordMap?.get(row.right)}
                                          tone={row.right.type === 'add' ? 'add' : 'context'}
                                        />
                                      ) : (
                                        ''
                                      )}
                                    </span>
                                  </div>
                                );
                              })}
                            </div>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                );
              })}
            </div>
          ) : (
            <div className="overflow-x-auto font-mono text-[11.5px] leading-[1.52]">
              {visibleHunks.map((hunk, hIdx) => {
                const wordMap = wordDiffMaps[hIdx];
                const hunkId = `${fileIndex}:${hIdx}`;
                const isHunkActive = activeHunkId === hunkId;
                let sawHunkAnchor = false;
                return (
                  <div key={hIdx}>
                    {hunk.lines.map((line, lIdx) => {
                      if (line.type === 'header') {
                        const isPrimaryHeader = !sawHunkAnchor && line.content.startsWith('@@ ');
                        if (isPrimaryHeader) sawHunkAnchor = true;
                        return (
                          <div
                            key={lIdx}
                            data-hunk-anchor={isPrimaryHeader ? hunkId : undefined}
                            className={`border-y border-[var(--border-subtle)] px-2.5 py-1 text-[10.5px] ${
                              isPrimaryHeader && isHunkActive
                                ? 'border-l-2 border-l-[var(--accent)] bg-[var(--accent-soft)] font-semibold text-[var(--accent-ink)]'
                                : 'bg-[var(--bg-surface-subtle)]/85 text-[var(--accent-ink)]'
                            }`}
                          >
                            {line.content}
                          </div>
                        );
                      }
                      const refLine = getReferenceLineNumber(line);
                      const isDelete = line.type === 'delete';
                      const lineSelected = isLineInRange(refLine, activeRange);
                      const rowTone = lineSelected
                        ? 'bg-[var(--accent-soft)] text-[var(--ink-primary)] ring-1 ring-inset ring-[var(--accent)]/35'
                        : line.type === 'add'
                          ? 'bg-[var(--diff-add-bg)] text-[var(--diff-add-ink)]'
                          : isDelete
                            ? 'bg-[var(--diff-del-bg)] text-[var(--diff-del-ink)]'
                            : 'text-[var(--ink-secondary)]';
                      const prefix = line.type === 'add' ? '+' : isDelete ? '-' : ' ';
                      return (
                        <div
                          key={lIdx}
                          data-testid="unified-diff-row"
                          className={`group/line flex pr-3 ${wrap ? 'w-full' : 'min-w-max'} ${rowTone}`}
                        >
                          {isDelete ? (
                            <>
                              {renderLineGutterButton(
                                line.oldLineNumber,
                                line.oldLineNumber !== null
                                  ? `Reference ${file.path} deleted line ${line.oldLineNumber}`
                                  : '',
                                'w-9'
                              )}
                              <span
                                aria-hidden="true"
                                className="w-8 shrink-0 select-none py-0.5 pr-1.5 text-right text-[10px] tabular-nums text-[var(--ink-faint)]"
                              />
                            </>
                          ) : (
                            <>
                              <span
                                aria-hidden="true"
                                className="w-8 shrink-0 select-none py-0.5 pr-1.5 text-right text-[10px] tabular-nums text-[var(--ink-faint)]"
                              >
                                {line.oldLineNumber ?? ''}
                              </span>
                              {renderLineGutterButton(
                                refLine,
                                refLine !== null ? `Reference ${file.path} line ${refLine}` : '',
                                'w-9'
                              )}
                            </>
                          )}
                          <span className="w-3.5 shrink-0 select-none py-0.5 text-center opacity-80">
                            {prefix}
                          </span>
                          <span
                            className={`py-0.5 ${
                              wrap ? 'min-w-0 flex-1 whitespace-pre-wrap break-all' : 'whitespace-pre'
                            }`}
                          >
                            <DiffCodeContent
                              code={line.content}
                              language={lang}
                              spans={wordMap?.get(line)}
                              tone={line.type}
                            />
                          </span>
                        </div>
                      );
                    })}
                  </div>
                );
              })}
            </div>
          )}

          {hasEnteredViewport && linesFolded && (
            <div className="border-t border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2 text-center">
              <button
                type="button"
                onClick={() => setShowAllLines(true)}
                className="rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
              >
                Show all {totalLines} lines（已折叠 {totalLines - maxInitialLines} 行）
              </button>
            </div>
          )}
        </>
      )}
    </section>
  );
});
