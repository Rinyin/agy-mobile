import { memo, useCallback, useEffect, useRef, useState } from 'react';
import {
  AlertCircle,
  Bot,
  Brain,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Circle,
  Clock,
  Copy,
  ExternalLink,
  FileCode2,
  FilePenLine,
  FilePlus2,
  FileText,
  GitBranch,
  Globe,
  History,
  Image as ImageIcon,
  Info,
  ListChecks,
  Loader2,
  Pencil,
  RotateCcw,
  Search,
  Terminal,
  Wrench,
  XCircle,
  Zap,
} from 'lucide-react';
import { useImeComposition } from '../lib/ime';
import {
  classifyToolKind,
  extractToolFilePath,
  formatOperationSummary,
  getOperationGroupDurationMs,
  getToolCallTiming,
  isFailedToolStatus,
  isTerminalToolStatus,
  type SemanticToolKind,
} from '../state/chatAccumulator';
import type {
  AttachmentSummary,
  ChatItem,
  ChatTimelineEntry,
  CheckpointDiffResponse,
  CheckpointInfo,
  CheckpointRestoreResponse,
  TurnMetrics,
} from '../types/models';
import {
  MIN_GENERATION_DURATION_MS,
  estimateStreamingTps,
  formatBytes,
  formatDurationMs,
  formatPercent1,
  formatTokenCount,
  formatTps,
} from '../utils/format';
import { DiffStatLabel } from './DiffStatLabel';
import { MarkdownBlock } from './MarkdownBlock';

const MAX_CONFIRMED_SEQ = Number.MAX_SAFE_INTEGER - 10_000;
const SCROLLABLE_GROUP_THRESHOLD = 8;

function useTransientCopy(durationMs = 1600) {
  const [copied, setCopied] = useState(false);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(
    () => () => {
      if (timerRef.current !== null) clearTimeout(timerRef.current);
    },
    []
  );

  const copy = useCallback(
    (value: string) => {
      void navigator.clipboard
        ?.writeText(value)
        .then(() => {
          setCopied(true);
          if (timerRef.current !== null) clearTimeout(timerRef.current);
          timerRef.current = setTimeout(() => {
            timerRef.current = null;
            setCopied(false);
          }, durationMs);
        })
        .catch(() => {});
    },
    [durationMs]
  );

  return { copied, copy };
}

function formatClockTime(iso?: string): string {
  if (!iso || iso.startsWith('0001-')) return '';
  const ts = Date.parse(iso);
  if (!Number.isFinite(ts)) return '';
  try {
    return new Date(ts).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' });
  } catch {
    return '';
  }
}

function formatCompactFileLabel(rawPath: string): string {
  const norm = rawPath.replace(/\\/g, '/');
  const parts = norm.split('/').filter(Boolean);
  if (parts.length <= 2) return norm;
  return `${parts[parts.length - 2]}/${parts[parts.length - 1]}`;
}

function SemanticToolIcon({ kind }: { kind: SemanticToolKind }) {
  const cls = 'h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]';
  switch (kind) {
    case 'read':
      return <FileText className={cls} />;
    case 'edit':
      return <FilePenLine className={cls} />;
    case 'write':
      return <FilePlus2 className={cls} />;
    case 'search':
      return <Search className={cls} />;
    case 'shell':
      return <Terminal className={cls} />;
    case 'web':
      return <Globe className={cls} />;
    case 'agent':
      return <Bot className={cls} />;
    default:
      return <Wrench className={cls} />;
  }
}

export interface TimelineCheckpointCallbacks {
  checkpoint?: CheckpointInfo | null;
  isSessionActive?: boolean;
  onLoadCheckpointDiff?: (turnId: string) => Promise<CheckpointDiffResponse | null>;
  onRestoreCheckpoint?: (turnId: string) => Promise<CheckpointRestoreResponse | null>;
}

interface TimelineEntryProps extends TimelineCheckpointCallbacks {
  entry: ChatTimelineEntry;
  onPreviewAttachment?: (att: AttachmentSummary) => void;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
  onRewind?: (seq: number) => void;
  onEditAndResend?: (seq: number, nextText: string) => void;
  onFork?: (seq: number) => void;
}

function areOperationGroupsEqual(
  prev: Extract<ChatTimelineEntry, { type: 'operation_group' }>,
  next: Extract<ChatTimelineEntry, { type: 'operation_group' }>
): boolean {
  if (prev === next) return true;
  if (
    prev.groupId !== next.groupId ||
    prev.stableKey !== next.stableKey ||
    prev.isActive !== next.isActive ||
    Boolean(prev.isParked) !== Boolean(next.isParked) ||
    prev.items.length !== next.items.length
  ) {
    return false;
  }
  for (let i = 0; i < prev.items.length; i++) {
    if (prev.items[i] !== next.items[i]) return false;
  }
  return true;
}

function areTimelineEntryPropsEqual(prev: TimelineEntryProps, next: TimelineEntryProps): boolean {
  if (prev.entry.type !== next.entry.type) return false;
  if (prev.onOpenFileLink !== next.onOpenFileLink) return false;
  if (prev.entry.type === 'operation_group' && next.entry.type === 'operation_group') {
    return areOperationGroupsEqual(prev.entry, next.entry);
  }
  if (prev.entry.type === 'single' && next.entry.type === 'single') {
    return (
      prev.entry.stableKey === next.entry.stableKey &&
      prev.entry.item === next.entry.item &&
      prev.checkpoint === next.checkpoint &&
      prev.isSessionActive === next.isSessionActive &&
      prev.onPreviewAttachment === next.onPreviewAttachment &&
      prev.onRewind === next.onRewind &&
      prev.onEditAndResend === next.onEditAndResend &&
      prev.onFork === next.onFork &&
      prev.onLoadCheckpointDiff === next.onLoadCheckpointDiff &&
      prev.onRestoreCheckpoint === next.onRestoreCheckpoint
    );
  }
  return false;
}

export const TimelineEntryView = memo(function TimelineEntryView({
  entry,
  checkpoint,
  isSessionActive,
  onPreviewAttachment,
  onOpenFileLink,
  onRewind,
  onEditAndResend,
  onFork,
  onLoadCheckpointDiff,
  onRestoreCheckpoint,
}: TimelineEntryProps) {
  if (entry.type === 'operation_group') {
    return <OperationGroupRow group={entry} onOpenFileLink={onOpenFileLink} />;
  }
  return (
    <SingleChatItem
      item={entry.item}
      checkpoint={checkpoint}
      isSessionActive={isSessionActive}
      onPreviewAttachment={onPreviewAttachment}
      onOpenFileLink={onOpenFileLink}
      onRewind={onRewind}
      onEditAndResend={onEditAndResend}
      onFork={onFork}
      onLoadCheckpointDiff={onLoadCheckpointDiff}
      onRestoreCheckpoint={onRestoreCheckpoint}
    />
  );
}, areTimelineEntryPropsEqual);

const SingleChatItem = memo(function SingleChatItem({
  item,
  checkpoint,
  isSessionActive,
  onPreviewAttachment,
  onOpenFileLink,
  onRewind,
  onEditAndResend,
  onFork,
  onLoadCheckpointDiff,
  onRestoreCheckpoint,
}: TimelineCheckpointCallbacks & {
  item: ChatItem;
  onPreviewAttachment?: (att: AttachmentSummary) => void;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
  onRewind?: (seq: number) => void;
  onEditAndResend?: (seq: number, nextText: string) => void;
  onFork?: (seq: number) => void;
}) {
  switch (item.kind) {
    case 'user_message':
      return (
        <UserMessageRow
          item={item}
          onPreviewAttachment={onPreviewAttachment}
          onRewind={onRewind}
          onEditAndResend={onEditAndResend}
          onFork={onFork}
        />
      );
    case 'agent_message':
      return (
        <AgentMessageRow
          item={item}
          checkpoint={checkpoint}
          isSessionActive={isSessionActive}
          onOpenFileLink={onOpenFileLink}
          onFork={onFork}
          onLoadCheckpointDiff={onLoadCheckpointDiff}
          onRestoreCheckpoint={onRestoreCheckpoint}
        />
      );
    case 'thought_block':
      return <ThoughtRow item={item} onOpenFileLink={onOpenFileLink} />;
    case 'tool_call':
      return <ToolCallRow item={item} onOpenFileLink={onOpenFileLink} />;
    case 'plan_card':
      return <PlanCardRow item={item} />;
    case 'diff_snippet':
      return <DiffSnippetRow item={item} onOpenFileLink={onOpenFileLink} />;
    case 'error_notice':
      return <ErrorNoticeRow item={item} />;
    case 'system_notice':
      return <SystemNoticeRow item={item} />;
  }
});

const UserMessageRow = memo(function UserMessageRow({
  item,
  onPreviewAttachment,
  onRewind,
  onEditAndResend,
  onFork,
}: {
  item: Extract<ChatItem, { kind: 'user_message' }>;
  onPreviewAttachment?: (att: AttachmentSummary) => void;
  onRewind?: (seq: number) => void;
  onEditAndResend?: (seq: number, nextText: string) => void;
  onFork?: (seq: number) => void;
}) {
  const [editing, setEditing] = useState(false);
  const [editDraft, setEditDraft] = useState(item.text);
  const editIme = useImeComposition();
  const { copied, copy } = useTransientCopy();
  const isConfirmed = item.seq > 0 && item.seq < MAX_CONFIRMED_SEQ;
  const clockLabel = formatClockTime(item.timestamp);

  const submitEdit = () => {
    const clean = editDraft.trim();
    if (!clean) return;
    setEditing(false);
    onEditAndResend?.(item.seq, clean);
  };

  return (
    <div className="group flex flex-col items-end py-2" data-testid={`user-message-${item.seq}`}>
      <div className="max-w-[85%] rounded-[18px] bg-[var(--bg-surface-subtle)] px-4 py-2.5 text-[14px] leading-[1.6] text-[var(--ink-primary)]">
        {editing ? (
          <div className="min-w-[280px] space-y-2">
            <textarea
              autoFocus
              aria-label="Edit message"
              rows={Math.min(8, Math.max(2, editDraft.split('\n').length))}
              value={editDraft}
              onChange={(e) => setEditDraft(e.target.value)}
              {...editIme.compositionProps}
              onKeyDown={(e) => {
                if (editIme.isComposing(e)) return;
                if (e.key === 'Escape') {
                  setEditing(false);
                  setEditDraft(item.text);
                } else if (e.key === 'Enter' && (e.ctrlKey || e.metaKey)) {
                  e.preventDefault();
                  submitEdit();
                }
              }}
              className="w-full resize-none rounded-xl border border-[var(--border-card)] bg-[var(--bg-surface)] px-3 py-2 text-[13.5px] leading-relaxed text-[var(--ink-primary)] focus:border-[var(--border-focus)] focus:outline-none"
            />
            <div className="flex flex-wrap items-center justify-between gap-2">
              <span className="text-[10.5px] text-[var(--ink-faint)]">
                仅回退对话上下文（约 16k 字符摘要），不会还原工作区文件
              </span>
              <div className="flex items-center gap-1.5">
                <button
                  type="button"
                  onClick={() => {
                    setEditing(false);
                    setEditDraft(item.text);
                  }}
                  className="rounded-full px-3 py-1 text-[11.5px] text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                >
                  取消
                </button>
                <button
                  type="button"
                  onClick={submitEdit}
                  className="rounded-full bg-[var(--ink-primary)] px-3 py-1 text-[11.5px] font-medium text-[var(--bg-surface)] transition hover:opacity-90"
                >
                  保存并重发
                </button>
              </div>
            </div>
          </div>
        ) : (
          <>
            {item.text && <div className="whitespace-pre-wrap break-words">{item.text}</div>}
            {item.attachments.length > 0 && (
              <div className="mt-2 flex flex-wrap gap-1.5">
                {item.attachments.map((att) => {
                  const isImg = att.kind === 'image' || att.mime_type.startsWith('image/');
                  return (
                    <button
                      key={att.attachment_id || att.filename}
                      type="button"
                      onClick={() => onPreviewAttachment?.(att)}
                      className="flex items-center gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 text-left text-[11.5px] text-[var(--ink-secondary)] transition hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)]"
                    >
                      {isImg && att.local_preview_url ? (
                        <img
                          src={att.local_preview_url}
                          alt={att.filename || 'Image attachment'}
                          className="h-9 w-9 shrink-0 rounded-lg border border-[var(--border-subtle)] object-cover"
                        />
                      ) : isImg ? (
                        <ImageIcon className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                      ) : (
                        <FileText className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
                      )}
                      <span className="max-w-[160px] truncate">{att.filename || 'Attachment'}</span>
                      {att.size > 0 && (
                        <span className="text-[10.5px] text-[var(--ink-faint)]">
                          {formatBytes(att.size)}
                        </span>
                      )}
                    </button>
                  );
                })}
              </div>
            )}
          </>
        )}
      </div>

      {/* Subtle Hover Action Bar (Timestamp / Copy / Edit / Rewind / Branch) */}
      {!editing && (item.text || isConfirmed) && (
        <div className="mt-1 flex items-center gap-0.5 opacity-0 transition-opacity group-hover:opacity-100 focus-within:opacity-100">
          {clockLabel && (
            <span className="mr-1 font-mono text-[10.5px] tabular-nums text-[var(--ink-faint)]">
              {clockLabel}
            </span>
          )}
          {item.text && (
            <button
              type="button"
              onClick={() => copy(item.text)}
              aria-label="复制消息"
              title="复制消息"
              className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              {copied ? (
                <>
                  <Check className="h-3 w-3 text-[var(--ok)]" />
                  <span>已复制</span>
                </>
              ) : (
                <>
                  <Copy className="h-3 w-3" />
                  <span>复制</span>
                </>
              )}
            </button>
          )}
          {isConfirmed && onEditAndResend && (
            <button
              type="button"
              onClick={() => {
                setEditDraft(item.text);
                setEditing(true);
              }}
              aria-label="修改消息"
              title="修改并重新发送（仅回退对话上下文，不还原文件）"
              className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <Pencil className="h-3 w-3" />
              <span>修改</span>
            </button>
          )}
          {isConfirmed && onRewind && (
            <button
              type="button"
              onClick={() => onRewind(item.seq)}
              aria-label="回退到此消息"
              title="仅回退对话上下文（约 16k 字符摘要）并将文字恢复到输入框，不会还原工作区文件"
              className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <RotateCcw className="h-3 w-3" />
              <span>回退</span>
            </button>
          )}
          {isConfirmed && onFork && (
            <button
              type="button"
              onClick={() => onFork(item.seq)}
              aria-label="从此消息创建分支"
              title="从此位置创建新分支"
              className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <GitBranch className="h-3 w-3" />
              <span>分支</span>
            </button>
          )}
        </div>
      )}
    </div>
  );
});

export const CheckpointInlinePanel = memo(function CheckpointInlinePanel({
  checkpoint,
  isSessionActive = false,
  onLoadCheckpointDiff,
  onRestoreCheckpoint,
}: {
  checkpoint: CheckpointInfo;
  isSessionActive?: boolean;
  onLoadCheckpointDiff?: (turnId: string) => Promise<CheckpointDiffResponse | null>;
  onRestoreCheckpoint?: (turnId: string) => Promise<CheckpointRestoreResponse | null>;
}) {
  const [open, setOpen] = useState(false);
  const [loading, setLoading] = useState(false);
  const [diff, setDiff] = useState<CheckpointDiffResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [confirmRestore, setConfirmRestore] = useState(false);
  const [restoring, setRestoring] = useState(false);
  const cancelRestoreRef = useRef<HTMLButtonElement>(null);

  useEffect(() => {
    setDiff(null);
    setError(null);
    setConfirmRestore(false);
  }, [checkpoint.turn_id, checkpoint.commit]);

  useEffect(() => {
    if (confirmRestore) {
      cancelRestoreRef.current?.focus();
    }
  }, [confirmRestore]);

  const handleToggle = async () => {
    const nextOpen = !open;
    setOpen(nextOpen);
    if (!nextOpen) {
      setConfirmRestore(false);
      return;
    }
    if (diff || loading || !onLoadCheckpointDiff) return;
    setLoading(true);
    setError(null);
    try {
      const res = await onLoadCheckpointDiff(checkpoint.turn_id);
      if (res) setDiff(res);
      else setError('未能加载该检查点差异。');
    } catch (err) {
      setError((err as Error).message || '加载检查点差异失败。');
    } finally {
      setLoading(false);
    }
  };

  const handleRestore = async () => {
    if (isSessionActive || restoring || !onRestoreCheckpoint) return;
    setRestoring(true);
    try {
      const res = await onRestoreCheckpoint(checkpoint.turn_id);
      if (res) {
        setConfirmRestore(false);
        setOpen(false);
      }
    } finally {
      setRestoring(false);
    }
  };

  return (
    <div className="contents">
      <button
        type="button"
        data-testid={`checkpoint-chip-${checkpoint.turn_id}`}
        aria-expanded={open}
        onClick={() => void handleToggle()}
        title={`查看本轮检查点差异 (${checkpoint.turn_id})`}
        className={`inline-flex items-center gap-1.5 rounded-full border px-2 py-0.5 transition ${
          open
            ? 'border-[var(--border-strong)] bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
            : 'border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/80 text-[var(--ink-muted)] hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)]'
        }`}
      >
        <History className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" />
        <DiffStatLabel
          additions={checkpoint.additions}
          deletions={checkpoint.deletions}
          filesChanged={checkpoint.files_changed}
        />
      </button>

      {open && (
        <div
          data-testid={`checkpoint-drawer-${checkpoint.turn_id}`}
          className="mt-2 w-full basis-full overflow-hidden rounded-2xl border border-[var(--border-card)] bg-[var(--bg-surface)] shadow-[var(--shadow-card)]"
        >
          <div className="flex flex-wrap items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[11.5px]">
            <div className="flex min-w-0 items-center gap-2">
              <History className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
              <span className="font-medium text-[var(--ink-primary)]">检查点快照</span>
              {checkpoint.commit && (
                <span className="rounded bg-[var(--bg-surface)] px-1.5 py-px font-mono text-[10.5px] text-[var(--ink-faint)] ring-1 ring-[var(--border-subtle)]">
                  {checkpoint.commit.slice(0, 7)}
                </span>
              )}
              <DiffStatLabel
                additions={checkpoint.additions}
                deletions={checkpoint.deletions}
                filesChanged={checkpoint.files_changed}
              />
            </div>

            {onRestoreCheckpoint &&
              (confirmRestore ? (
                <div
                  data-testid={`checkpoint-restore-confirm-${checkpoint.turn_id}`}
                  className="inline-flex flex-wrap items-center gap-1.5 rounded-lg border border-[var(--warn)]/40 bg-[var(--warn-soft)] px-2 py-0.5 text-[11px] text-[var(--warn)]"
                >
                  <span>将自动保存恢复前备份快照（pre_restore）</span>
                  <button
                    ref={cancelRestoreRef}
                    type="button"
                    onClick={() => setConfirmRestore(false)}
                    className="rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10.5px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] hover:text-[var(--ink-primary)]"
                  >
                    取消
                  </button>
                  <button
                    type="button"
                    disabled={isSessionActive || restoring}
                    onClick={() => void handleRestore()}
                    className="inline-flex items-center gap-1 rounded bg-[var(--warn)] px-2 py-0.5 text-[10.5px] font-semibold text-white hover:brightness-95 disabled:opacity-50"
                  >
                    {restoring && <Loader2 className="h-2.5 w-2.5 animate-spin" />}
                    <span>确认恢复</span>
                  </button>
                </div>
              ) : (
                <button
                  type="button"
                  disabled={isSessionActive}
                  onClick={() => setConfirmRestore(true)}
                  title={
                    isSessionActive
                      ? '请等待当前轮次停止后再恢复检查点'
                      : '将工作区文件恢复到此检查点（自动保存恢复前备份 ref）'
                  }
                  className="inline-flex items-center gap-1 rounded-full border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 py-0.5 text-[11px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)] disabled:cursor-not-allowed disabled:opacity-45"
                >
                  <RotateCcw className="h-3 w-3" />
                  <span>Restore files to this checkpoint</span>
                </button>
              ))}
          </div>

          {loading ? (
            <div className="flex items-center gap-2 px-3.5 py-3 text-[12px] text-[var(--ink-muted)]">
              <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--accent)]" />
              <span>正在加载检查点差异…</span>
            </div>
          ) : error ? (
            <div className="px-3.5 py-2.5 text-[12px] text-[var(--danger)]">{error}</div>
          ) : diff?.diff ? (
            <>
              {diff.truncated && (
                <div className="border-b border-[var(--border-subtle)] bg-[var(--warn-soft)] px-3 py-1 text-[11px] text-[var(--warn)]">
                  差异内容超过 2 MiB，已截断预览。
                </div>
              )}
              <MiniDiffPreview diff={diff.diff} />
            </>
          ) : (
            <div className="px-3.5 py-2.5 text-[12px] text-[var(--ink-faint)]">
              此检查点相对基准无文件差异。
            </div>
          )}
        </div>
      )}
    </div>
  );
});

export const CheckpointTurnFooter = memo(function CheckpointTurnFooter({
  checkpoint,
  isSessionActive,
  onLoadCheckpointDiff,
  onRestoreCheckpoint,
}: {
  checkpoint: CheckpointInfo;
  isSessionActive?: boolean;
  onLoadCheckpointDiff?: (turnId: string) => Promise<CheckpointDiffResponse | null>;
  onRestoreCheckpoint?: (turnId: string) => Promise<CheckpointRestoreResponse | null>;
}) {
  return (
    <div className="flex flex-wrap items-center justify-end gap-2 py-1">
      <CheckpointInlinePanel
        checkpoint={checkpoint}
        isSessionActive={isSessionActive}
        onLoadCheckpointDiff={onLoadCheckpointDiff}
        onRestoreCheckpoint={onRestoreCheckpoint}
      />
    </div>
  );
});

function buildTurnMetricsTooltip(m: TurnMetrics): string {
  const lines: string[] = [];
  const hasGenTps = m.generation_ms >= MIN_GENERATION_DURATION_MS && m.generation_tps > 0;
  if (hasGenTps || m.tps > 0) {
    const speedParts: string[] = [];
    if (hasGenTps) speedParts.push(`${formatTps(m.generation_tps)} (gen)`);
    if (m.tps > 0) speedParts.push(`${formatTps(m.tps)} (overall)`);
    lines.push(`Speed: ${speedParts.join(' · ')}`);
  }
  if (m.duration_ms > 0 || m.ttft_ms > 0) {
    const parts: string[] = [];
    if (m.ttft_ms > 0) parts.push(`TTFT ${formatDurationMs(m.ttft_ms)}`);
    if (m.generation_ms > 0) parts.push(`Gen ${formatDurationMs(m.generation_ms)}`);
    if (m.duration_ms > 0) parts.push(`Total ${formatDurationMs(m.duration_ms)}`);
    lines.push(`Timing: ${parts.join(' · ')}`);
  }
  if (m.cached_read_tokens > 0 || m.cached_write_tokens > 0 || m.cache_hit_percent > 0) {
    lines.push(
      `Cache: ${formatPercent1(m.cache_hit_percent)} hit (${formatTokenCount(m.cached_read_tokens)} read, ${formatTokenCount(m.cached_write_tokens)} write, ${formatTokenCount(m.uncached_input_tokens)} uncached)`
    );
  }
  if (m.input_tokens > 0 || m.output_tokens > 0 || m.thought_tokens > 0) {
    lines.push(
      `Tokens: ${formatTokenCount(m.input_tokens)} in · ${formatTokenCount(m.output_tokens)} out` +
        (m.thought_tokens > 0 ? ` (${formatTokenCount(m.thought_tokens)} thought)` : '')
    );
  }
  return lines.join('\n');
}

const AgentMessageRow = memo(function AgentMessageRow({
  item,
  checkpoint,
  isSessionActive,
  onOpenFileLink,
  onFork,
  onLoadCheckpointDiff,
  onRestoreCheckpoint,
}: TimelineCheckpointCallbacks & {
  item: Extract<ChatItem, { kind: 'agent_message' }>;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
  onFork?: (seq: number) => void;
}) {
  const [nowMs, setNowMs] = useState(() => Date.now());
  const { copied, copy } = useTransientCopy();

  useEffect(() => {
    if (
      !item.isStreaming ||
      (!item.streamStartedAtMs && item.streamActiveDurationMs === undefined)
    ) {
      return;
    }
    const timer = setInterval(() => setNowMs(Date.now()), 400);
    return () => clearInterval(timer);
  }, [item.isStreaming, item.streamStartedAtMs, item.streamActiveDurationMs]);

  const liveTps = item.isStreaming
    ? estimateStreamingTps(
        item.text,
        item.streamStartedAtMs,
        nowMs,
        item.streamActiveDurationMs !== undefined || item.streamLastChunkAtMs !== undefined
          ? {
              activeDurationMs: item.streamActiveDurationMs,
              lastChunkAtMs: item.streamLastChunkAtMs,
            }
          : undefined
      )
    : null;

  const tm = !item.isStreaming ? item.turnMetrics : null;
  const footerParts: string[] = [];
  if (tm) {
    const displayTps =
      tm.generation_ms >= MIN_GENERATION_DURATION_MS && tm.generation_tps > 0
        ? tm.generation_tps
        : 0;
    if (displayTps > 0) {
      footerParts.push(formatTps(displayTps));
    }
    if (tm.cached_read_tokens > 0 || tm.cache_hit_percent > 0) {
      const readLabel =
        tm.cached_read_tokens > 0 ? ` (${formatTokenCount(tm.cached_read_tokens)} read)` : '';
      footerParts.push(`Cache ${formatPercent1(tm.cache_hit_percent)}${readLabel}`);
    }
    if (tm.duration_ms > 0) {
      footerParts.push(formatDurationMs(tm.duration_ms));
    }
  }

  const canForkHere = !item.isStreaming && item.seq > 0 && item.seq < MAX_CONFIRMED_SEQ && Boolean(onFork);

  return (
    <div className="group py-2.5">
      <MarkdownBlock
        text={item.text}
        isStreaming={item.isStreaming}
        onOpenFileLink={onOpenFileLink}
      />
      {item.isStreaming && (
        <div className="mt-1.5 flex items-center gap-2">
          <span
            aria-label="Streaming"
            className="inline-block h-3.5 w-1.5 rounded-sm bg-[var(--accent)] agy-pulse"
          />
          {liveTps !== null && (
            <span
              data-testid="live-streaming-tps"
              className="inline-flex items-center gap-1 rounded-full bg-[var(--bg-surface-subtle)] px-2 py-0.5 font-mono text-[10.5px] text-[var(--ink-muted)]"
            >
              <Zap className="h-2.5 w-2.5 text-[var(--accent)]" />
              <span>~{formatTps(liveTps)}</span>
            </span>
          )}
        </div>
      )}

      {!item.isStreaming && (
        <div className="mt-1.5 flex flex-wrap items-center justify-between gap-2">
          <div className="flex items-center gap-0.5 opacity-0 transition-opacity group-hover:opacity-100 focus-within:opacity-100">
            <button
              type="button"
              onClick={() => copy(item.text)}
              aria-label="复制回答"
              title="复制回答"
              className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              {copied ? (
                <>
                  <Check className="h-3 w-3 text-[var(--ok)]" />
                  <span>已复制</span>
                </>
              ) : (
                <>
                  <Copy className="h-3 w-3" />
                  <span>复制</span>
                </>
              )}
            </button>
            {canForkHere && (
              <button
                type="button"
                onClick={() => onFork?.(item.seq)}
                aria-label="从此处分支"
                title="从此处创建新对话分支"
                className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <GitBranch className="h-3 w-3" />
                <span>从此处分支</span>
              </button>
            )}
          </div>

          {tm && footerParts.length > 0 && (
            <div
              data-testid="turn-metrics-footer"
              title={buildTurnMetricsTooltip(tm)}
              className="inline-flex flex-wrap items-center gap-1.5 font-mono text-[10.5px] text-[var(--ink-faint)] select-none"
            >
              <span>{footerParts.join(' · ')}</span>
            </div>
          )}

          {checkpoint && (
            <CheckpointInlinePanel
              checkpoint={checkpoint}
              isSessionActive={isSessionActive}
              onLoadCheckpointDiff={onLoadCheckpointDiff}
              onRestoreCheckpoint={onRestoreCheckpoint}
            />
          )}
        </div>
      )}
    </div>
  );
});

/**
 * Collapsible tool/thought work-group row adapted from pingdotgg/t3code
 * (`apps/web/src/components/chat/TimelineWorkGroupRows.tsx` @ 37abfb40, MIT).
 * Keeps active groups and any group containing a failed tool call expanded by default.
 */
const OperationGroupRow = memo(function OperationGroupRow({
  group,
  onOpenFileLink,
}: {
  group: Extract<ChatTimelineEntry, { type: 'operation_group' }>;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
}) {
  const [userToggled, setUserToggled] = useState<boolean | null>(null);
  const [nowMs, setNowMs] = useState(() => Date.now());
  const hasFailure = group.items.some(
    (it) => it.kind === 'tool_call' && isFailedToolStatus(it.status)
  );
  const expanded = userToggled !== null ? userToggled : group.isActive || hasFailure;
  const summary = formatOperationSummary(
    group.items,
    group.isActive,
    hasFailure,
    Boolean(group.isParked)
  );

  useEffect(() => {
    if (!group.isActive) return;
    const timer = setInterval(() => setNowMs(Date.now()), 500);
    return () => clearInterval(timer);
  }, [group.isActive]);

  const liveDurationMs = group.isActive ? getOperationGroupDurationMs(group.items, nowMs) : null;
  const useBoundedScroll = group.items.length > SCROLLABLE_GROUP_THRESHOLD;

  return (
    <div className="my-1" data-testid="operation-group-row">
      <button
        type="button"
        aria-expanded={expanded}
        aria-label={hasFailure ? `${summary}, tool call failed` : summary}
        onClick={() => setUserToggled(!expanded)}
        className="flex h-8 w-full items-center gap-2 rounded-xl px-2 text-left text-[13px] transition hover:bg-[var(--bg-surface-subtle)]"
      >
        {group.isActive ? (
          <Loader2
            data-testid="opgroup-spinner"
            className="h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]"
          />
        ) : group.isParked ? (
          <Clock className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
        ) : hasFailure ? (
          <AlertCircle className="h-3.5 w-3.5 shrink-0 text-[var(--danger)]" />
        ) : (
          <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-[var(--ok)]" />
        )}
        <span
          className={`flex-1 truncate ${
            hasFailure
              ? 'font-medium text-[var(--danger)]'
              : expanded || group.isActive
                ? 'font-medium text-[var(--ink-primary)]'
                : 'text-[var(--ink-muted)]'
          }`}
        >
          {summary}
        </span>
        {liveDurationMs !== null && liveDurationMs >= 100 && (
          <span className="shrink-0 font-mono text-[10.5px] tabular-nums text-[var(--ink-faint)]">
            {formatDurationMs(liveDurationMs)}
          </span>
        )}
        {expanded ? (
          <ChevronDown className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
        ) : (
          <ChevronRight className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
        )}
      </button>

      {expanded && (
        <div
          data-testid="operation-group-body"
          className={`ml-3.5 mt-1 space-y-1.5 border-l-2 pl-3 pb-1 ${
            hasFailure ? 'border-[var(--danger)]/35' : 'border-[var(--border-subtle)]'
          } ${useBoundedScroll ? 'max-h-[min(18rem,50dvh)] overflow-y-auto pr-1' : ''}`}
        >
          {group.items.map((sub) => {
            if (sub.kind === 'thought_block') {
              return (
                <ThoughtRow
                  key={sub.id}
                  item={sub}
                  compact
                  forceSettled={!group.isActive}
                  onOpenFileLink={onOpenFileLink}
                />
              );
            }
            if (sub.kind === 'tool_call') {
              return (
                <ToolCallRow
                  key={sub.id}
                  item={sub}
                  compact
                  forceSettled={!group.isActive}
                  onOpenFileLink={onOpenFileLink}
                />
              );
            }
            if (sub.kind === 'plan_card') {
              return <PlanCardRow key={sub.id} item={sub} compact />;
            }
            return null;
          })}
        </div>
      )}
    </div>
  );
}, (prev, next) =>
  prev.onOpenFileLink === next.onOpenFileLink && areOperationGroupsEqual(prev.group, next.group)
);

const ThoughtRow = memo(function ThoughtRow({
  item,
  compact = false,
  forceSettled = false,
  onOpenFileLink,
}: {
  item: Extract<ChatItem, { kind: 'thought_block' }>;
  compact?: boolean;
  forceSettled?: boolean;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
}) {
  const streaming = !forceSettled && item.isStreaming;
  const [userToggled, setUserToggled] = useState<boolean | null>(null);
  const expanded = userToggled !== null ? userToggled : streaming;
  const preview = item.text.replace(/\s+/g, ' ').trim();

  return (
    <div
      className={
        compact
          ? 'rounded-xl bg-[var(--bg-surface-subtle)]/70 px-2.5 py-1.5'
          : 'my-1 rounded-xl bg-[var(--bg-surface-subtle)]/75 px-3 py-2'
      }
    >
      <button
        type="button"
        aria-expanded={expanded}
        onClick={() => setUserToggled(!expanded)}
        className="flex w-full items-center gap-2 text-left text-[12.5px] text-[var(--ink-muted)] hover:text-[var(--ink-primary)]"
      >
        <Brain
          className={`h-3.5 w-3.5 shrink-0 ${streaming ? 'agy-pulse text-[var(--accent)]' : 'text-[var(--ink-faint)]'}`}
          strokeWidth={1.7}
        />
        <span className="shrink-0 font-medium text-[var(--ink-secondary)]">
          {streaming ? '思考中…' : '思考过程'}
        </span>
        {!expanded && preview && (
          <span className="truncate text-[11.5px] text-[var(--ink-faint)]">{preview}</span>
        )}
        <span className="ml-auto shrink-0">
          {expanded ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
        </span>
      </button>
      {expanded && (
        <div className="mt-1.5 border-l-2 border-[var(--border-subtle)] pl-2.5 text-[12.5px] leading-relaxed text-[var(--ink-muted)]">
          <MarkdownBlock
            text={item.text}
            isStreaming={streaming}
            onOpenFileLink={onOpenFileLink}
            className="!text-[12.5px] !leading-relaxed !text-[var(--ink-muted)]"
          />
        </div>
      )}
    </div>
  );
});

const ToolCallRow = memo(function ToolCallRow({
  item,
  compact = false,
  forceSettled = false,
  onOpenFileLink,
}: {
  item: Extract<ChatItem, { kind: 'tool_call' }>;
  compact?: boolean;
  forceSettled?: boolean;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
}) {
  const [expanded, setExpanded] = useState(false);
  const [nowMs, setNowMs] = useState(() => Date.now());
  const inputCopy = useTransientCopy();
  const outputCopy = useTransientCopy();

  const terminal = forceSettled || isTerminalToolStatus(item.status);
  const failed = isFailedToolStatus(item.status);
  const toolKind = classifyToolKind(item.toolName, item.title);
  const timing = getToolCallTiming(item);
  const filePath = extractToolFilePath(item);

  useEffect(() => {
    if (terminal || !timing.startedAtMs) return;
    const timer = setInterval(() => setNowMs(Date.now()), 500);
    return () => clearInterval(timer);
  }, [terminal, timing.startedAtMs]);

  const durationMs =
    timing.startedAtMs !== undefined
      ? terminal
        ? timing.completedAtMs !== undefined && timing.completedAtMs > timing.startedAtMs
          ? timing.completedAtMs - timing.startedAtMs
          : null
        : nowMs > timing.startedAtMs
          ? nowMs - timing.startedAtMs
          : null
      : null;

  return (
    <div
      className={
        compact
          ? 'rounded-xl bg-[var(--bg-surface-subtle)]/70 px-2.5 py-1.5'
          : 'my-1 rounded-xl bg-[var(--bg-surface-subtle)]/75 px-3 py-2'
      }
    >
      <div className="flex items-center gap-1.5">
        <button
          type="button"
          aria-expanded={expanded}
          onClick={() => setExpanded((v) => !v)}
          className="flex min-w-0 flex-1 items-center gap-2 text-left text-[12.5px]"
        >
          {!terminal ? (
            <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]" />
          ) : failed ? (
            <XCircle className="h-3.5 w-3.5 shrink-0 text-[var(--danger)]" />
          ) : (
            <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-[var(--ok)]" />
          )}
          <SemanticToolIcon kind={toolKind} />
          <span className="truncate font-medium text-[var(--ink-primary)]">
            {item.title || item.toolName}
          </span>
          {item.title && item.toolName && item.title !== item.toolName && (
            <span className="hidden shrink-0 rounded-md bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-faint)] sm:inline">
              {item.toolName}
            </span>
          )}
          {durationMs !== null && durationMs >= 50 && (
            <span
              data-testid={`tool-duration-${item.toolCallId}`}
              className="ml-auto shrink-0 font-mono text-[10.5px] tabular-nums text-[var(--ink-faint)]"
            >
              {formatDurationMs(durationMs)}
            </span>
          )}
          <span
            className={`${durationMs !== null && durationMs >= 50 ? '' : 'ml-auto'} shrink-0 text-[var(--ink-faint)]`}
          >
            {expanded ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
          </span>
        </button>

        {filePath && onOpenFileLink && (
          <button
            type="button"
            onClick={() => void onOpenFileLink(filePath)}
            title={`在右侧检查器中打开 ${filePath}`}
            aria-label={`Open ${filePath}`}
            className="hidden max-w-[160px] shrink-0 items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--accent-ink)] transition hover:border-[var(--border-strong)] hover:bg-[var(--bg-surface-hover)] md:inline-flex"
          >
            <span className="truncate">{formatCompactFileLabel(filePath)}</span>
            <ExternalLink className="h-2.5 w-2.5 shrink-0 opacity-70" />
          </button>
        )}
      </div>

      {expanded && (
        <div className="mt-2 space-y-2 border-t border-[var(--border-subtle)] pt-2 font-mono text-[11.5px]">
          {filePath && onOpenFileLink && (
            <button
              type="button"
              onClick={() => void onOpenFileLink(filePath)}
              className="inline-flex max-w-full items-center gap-1 rounded-md bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] text-[var(--accent-ink)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface-hover)]"
            >
              <FileCode2 className="h-3 w-3 shrink-0" />
              <span className="truncate">{filePath}</span>
              <ExternalLink className="h-2.5 w-2.5 shrink-0 opacity-70" />
            </button>
          )}
          {item.inputSummary && (
            <div>
              <div className="mb-0.5 flex items-center justify-between font-sans text-[10.5px] font-medium uppercase tracking-wider text-[var(--ink-faint)]">
                <span>Input</span>
                <button
                  type="button"
                  onClick={() => inputCopy.copy(item.inputSummary)}
                  aria-label="Copy input"
                  className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 normal-case tracking-normal text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                >
                  {inputCopy.copied ? (
                    <>
                      <Check className="h-3 w-3 text-[var(--ok)]" />
                      <span>已复制</span>
                    </>
                  ) : (
                    <>
                      <Copy className="h-3 w-3" />
                      <span>Copy Input</span>
                    </>
                  )}
                </button>
              </div>
              <pre className="m-0 max-h-40 overflow-auto rounded-xl bg-[var(--bg-code)] p-2.5 text-[var(--ink-secondary)]">
                {item.inputSummary}
              </pre>
            </div>
          )}
          {item.output && (
            <div>
              <div className="mb-0.5 flex items-center justify-between font-sans text-[10.5px] font-medium uppercase tracking-wider text-[var(--ink-faint)]">
                <span>Output</span>
                <button
                  type="button"
                  onClick={() => outputCopy.copy(item.output)}
                  aria-label="Copy output"
                  className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 normal-case tracking-normal text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                >
                  {outputCopy.copied ? (
                    <>
                      <Check className="h-3 w-3 text-[var(--ok)]" />
                      <span>已复制</span>
                    </>
                  ) : (
                    <>
                      <Copy className="h-3 w-3" />
                      <span>Copy Output</span>
                    </>
                  )}
                </button>
              </div>
              <pre className="m-0 max-h-52 overflow-auto rounded-xl bg-[var(--bg-code)] p-2.5 text-[var(--ink-secondary)]">
                {item.output}
              </pre>
            </div>
          )}
          {item.diffPreview && (
            <div>
              <div className="mb-0.5 font-sans text-[10.5px] font-medium uppercase tracking-wider text-[var(--ink-faint)]">
                Diff Preview
              </div>
              <MiniDiffPreview diff={item.diffPreview} />
            </div>
          )}
        </div>
      )}
    </div>
  );
});

const PlanCardRow = memo(function PlanCardRow({
  item,
  compact = false,
}: {
  item: Extract<ChatItem, { kind: 'plan_card' }>;
  compact?: boolean;
}) {
  const doneCount = item.steps.filter((s) =>
    ['completed', 'done', 'finished', 'success'].includes(s.status.toLowerCase())
  ).length;

  return (
    <div
      className={
        compact
          ? 'rounded-xl bg-[var(--bg-surface-subtle)]/75 px-3 py-2'
          : 'my-2 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/65 px-3.5 py-2.5'
      }
    >
      <div className="mb-1.5 flex items-center justify-between text-[12px]">
        <span className="flex items-center gap-1.5 font-medium text-[var(--ink-primary)]">
          <ListChecks className="h-3.5 w-3.5 text-[var(--accent)]" />
          Execution Plan
        </span>
        <span className="text-[11px] tabular-nums text-[var(--ink-muted)]">
          {doneCount}/{item.steps.length} done
        </span>
      </div>
      <ul className="space-y-1 text-[12.5px]">
        {item.steps.map((step) => {
          const st = step.status.toLowerCase();
          const isDone = ['completed', 'done', 'finished', 'success'].includes(st);
          const isWorking = ['in_progress', 'in-progress', 'running'].includes(st);
          return (
            <li key={step.id} className="flex items-start gap-2">
              {isDone ? (
                <CheckCircle2 className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[var(--ok)]" />
              ) : isWorking ? (
                <Loader2 className="mt-0.5 h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]" />
              ) : (
                <Circle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[var(--border-strong)]" />
              )}
              <span
                className={
                  isDone ? 'text-[var(--ink-muted)] line-through' : 'text-[var(--ink-primary)]'
                }
              >
                {step.title}
              </span>
            </li>
          );
        })}
      </ul>
    </div>
  );
});

const DiffSnippetRow = memo(function DiffSnippetRow({
  item,
  onOpenFileLink,
}: {
  item: Extract<ChatItem, { kind: 'diff_snippet' }>;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
}) {
  return (
    <div className="my-2 overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)]">
      <div className="flex items-center gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)]">
        <FileCode2 className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
        {item.path && onOpenFileLink ? (
          <button
            type="button"
            onClick={() => void onOpenFileLink(item.path)}
            className="inline-flex min-w-0 items-center gap-1 font-mono text-[11.5px] text-[var(--accent-ink)] hover:underline"
          >
            <span className="truncate">{item.path}</span>
            <ExternalLink className="h-2.5 w-2.5 shrink-0 opacity-70" />
          </button>
        ) : (
          <span className="font-mono text-[11.5px]">{item.path || 'Patch'}</span>
        )}
      </div>
      <MiniDiffPreview diff={item.unifiedDiff} />
    </div>
  );
});

export function MiniDiffPreview({ diff }: { diff: string }) {
  const lines = diff.replace(/\r\n/g, '\n').split('\n');
  return (
    <pre className="m-0 max-h-56 overflow-auto bg-[var(--bg-code)] p-2.5 font-mono text-[11.5px] leading-[1.5]">
      {lines.map((line, i) => {
        const isAdd = line.startsWith('+') && !line.startsWith('+++');
        const isDel = line.startsWith('-') && !line.startsWith('---');
        const isHdr = line.startsWith('@@') || line.startsWith('---') || line.startsWith('+++');
        return (
          <div
            key={i}
            className={
              isAdd
                ? 'bg-[var(--diff-add-bg)] px-1 text-[var(--diff-add-ink)]'
                : isDel
                  ? 'bg-[var(--diff-del-bg)] px-1 text-[var(--diff-del-ink)]'
                  : isHdr
                    ? 'px-1 text-[var(--accent-ink)]'
                    : 'px-1 text-[var(--ink-secondary)]'
            }
          >
            {line || ' '}
          </div>
        );
      })}
    </pre>
  );
}

const ErrorNoticeRow = memo(function ErrorNoticeRow({
  item,
}: {
  item: Extract<ChatItem, { kind: 'error_notice' }>;
}) {
  return (
    <div className="my-2 flex items-start gap-2.5 rounded-2xl border border-[var(--danger)]/25 bg-[var(--danger-soft)] px-3.5 py-2.5 text-[12.5px] text-[var(--danger)]">
      <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
      <div className="min-w-0">
        {item.errorCode && (
          <span className="mr-2 rounded-md bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] font-semibold">
            {item.errorCode}
          </span>
        )}
        <span className="text-[var(--ink-primary)]">{item.message}</span>
      </div>
    </div>
  );
});

const SystemNoticeRow = memo(function SystemNoticeRow({
  item,
}: {
  item: Extract<ChatItem, { kind: 'system_notice' }>;
}) {
  return (
    <div className="my-1.5 flex items-center justify-center gap-1.5 py-1 text-[11.5px] text-[var(--ink-faint)]">
      <Info className="h-3.5 w-3.5" />
      <span>{item.message}</span>
    </div>
  );
});
