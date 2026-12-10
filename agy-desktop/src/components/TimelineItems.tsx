import { memo, useEffect, useState } from 'react';
import {
  AlertCircle,
  Brain,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Circle,
  Clock,
  Copy,
  FileCode2,
  FileText,
  GitBranch,
  Image as ImageIcon,
  Info,
  ListChecks,
  Loader2,
  Pencil,
  RotateCcw,
  Terminal,
  Wrench,
  XCircle,
  Zap,
} from 'lucide-react';
import {
  formatOperationSummary,
  isFailedToolStatus,
  isTerminalToolStatus,
} from '../state/chatAccumulator';
import type { AttachmentSummary, ChatItem, ChatTimelineEntry, TurnMetrics } from '../types/models';
import {
  estimateStreamingTps,
  formatBytes,
  formatDurationMs,
  formatPercent1,
  formatTokenCount,
  formatTps,
} from '../utils/format';
import { useImeComposition } from '../lib/ime';
import { MarkdownBlock } from './MarkdownBlock';

const MAX_CONFIRMED_SEQ = Number.MAX_SAFE_INTEGER - 10_000;

interface TimelineEntryProps {
  entry: ChatTimelineEntry;
  onPreviewAttachment?: (att: AttachmentSummary) => void;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
  onRewind?: (seq: number) => void;
  onEditAndResend?: (seq: number, nextText: string) => void;
  onFork?: (seq: number) => void;
}

export const TimelineEntryView = memo(function TimelineEntryView({
  entry,
  onPreviewAttachment,
  onOpenFileLink,
  onRewind,
  onEditAndResend,
  onFork,
}: TimelineEntryProps) {
  if (entry.type === 'operation_group') {
    return <OperationGroupRow group={entry} />;
  }
  return (
    <SingleChatItem
      item={entry.item}
      onPreviewAttachment={onPreviewAttachment}
      onOpenFileLink={onOpenFileLink}
      onRewind={onRewind}
      onEditAndResend={onEditAndResend}
      onFork={onFork}
    />
  );
});

const SingleChatItem = memo(function SingleChatItem({
  item,
  onPreviewAttachment,
  onOpenFileLink,
  onRewind,
  onEditAndResend,
  onFork,
}: {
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
      return <AgentMessageRow item={item} onOpenFileLink={onOpenFileLink} onFork={onFork} />;
    case 'thought_block':
      return <ThoughtRow item={item} />;
    case 'tool_call':
      return <ToolCallRow item={item} />;
    case 'plan_card':
      return <PlanCardRow item={item} />;
    case 'diff_snippet':
      return <DiffSnippetRow item={item} />;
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
  const isConfirmed = item.seq > 0 && item.seq < MAX_CONFIRMED_SEQ;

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
            <div className="flex items-center justify-end gap-1.5">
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

      {/* Subtle Hover Action Bar (Edit / Rewind / Branch) */}
      {isConfirmed && !editing && (
        <div className="mt-1 flex items-center gap-0.5 opacity-0 transition-opacity group-hover:opacity-100 focus-within:opacity-100">
          {onEditAndResend && (
            <button
              type="button"
              onClick={() => {
                setEditDraft(item.text);
                setEditing(true);
              }}
              aria-label="修改消息"
              title="修改并重新发送"
              className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <Pencil className="h-3 w-3" />
              <span>修改</span>
            </button>
          )}
          {onRewind && (
            <button
              type="button"
              onClick={() => onRewind(item.seq)}
              aria-label="回退到此消息"
              title="回退到此消息并将文字恢复到输入框"
              className="inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-[11px] text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <RotateCcw className="h-3 w-3" />
              <span>回退</span>
            </button>
          )}
          {onFork && (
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

function buildTurnMetricsTooltip(m: TurnMetrics): string {
  const lines: string[] = [];
  if (m.generation_tps > 0 || m.tps > 0) {
    lines.push(
      `Speed: ${formatTps(m.generation_tps > 0 ? m.generation_tps : m.tps)} (gen) · ${formatTps(m.tps)} (overall)`
    );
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
  onOpenFileLink,
  onFork,
}: {
  item: Extract<ChatItem, { kind: 'agent_message' }>;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
  onFork?: (seq: number) => void;
}) {
  const [nowMs, setNowMs] = useState(() => Date.now());
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (!item.isStreaming || !item.streamStartedAtMs) return;
    const timer = setInterval(() => setNowMs(Date.now()), 400);
    return () => clearInterval(timer);
  }, [item.isStreaming, item.streamStartedAtMs]);

  const liveTps = item.isStreaming
    ? estimateStreamingTps(item.text, item.streamStartedAtMs, nowMs)
    : null;

  const tm = !item.isStreaming ? item.turnMetrics : null;
  const footerParts: string[] = [];
  if (tm) {
    const displayTps = tm.generation_tps > 0 ? tm.generation_tps : tm.tps;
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

  const handleCopy = () => {
    void navigator.clipboard
      ?.writeText(item.text)
      .then(() => {
        setCopied(true);
        setTimeout(() => setCopied(false), 1600);
      })
      .catch(() => {});
  };

  const canForkHere = !item.isStreaming && item.seq > 0 && item.seq < MAX_CONFIRMED_SEQ && Boolean(onFork);

  return (
    <div className="group py-2.5">
      <MarkdownBlock text={item.text} onOpenFileLink={onOpenFileLink} />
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
              onClick={handleCopy}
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
        </div>
      )}
    </div>
  );
});

const OperationGroupRow = memo(function OperationGroupRow({
  group,
}: {
  group: Extract<ChatTimelineEntry, { type: 'operation_group' }>;
}) {
  const [userToggled, setUserToggled] = useState<boolean | null>(null);
  const expanded = userToggled !== null ? userToggled : group.isActive;
  const hasFailure = group.items.some(
    (it) => it.kind === 'tool_call' && isFailedToolStatus(it.status)
  );
  const summary = formatOperationSummary(
    group.items,
    group.isActive,
    hasFailure,
    Boolean(group.isParked)
  );

  return (
    <div className="my-1" data-testid="operation-group-row">
      <button
        type="button"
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
            expanded || group.isActive ? 'font-medium text-[var(--ink-primary)]' : 'text-[var(--ink-muted)]'
          }`}
        >
          {summary}
        </span>
        {expanded ? (
          <ChevronDown className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
        ) : (
          <ChevronRight className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
        )}
      </button>

      {expanded && (
        <div className="ml-3.5 mt-1 space-y-1.5 border-l-2 border-[var(--border-subtle)] pl-3 pb-1">
          {group.items.map((sub) => {
            if (sub.kind === 'thought_block') {
              return <ThoughtRow key={sub.id} item={sub} compact forceSettled={!group.isActive} />;
            }
            if (sub.kind === 'tool_call') {
              return <ToolCallRow key={sub.id} item={sub} compact forceSettled={!group.isActive} />;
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
});

const ThoughtRow = memo(function ThoughtRow({
  item,
  compact = false,
  forceSettled = false,
}: {
  item: Extract<ChatItem, { kind: 'thought_block' }>;
  compact?: boolean;
  forceSettled?: boolean;
}) {
  const streaming = !forceSettled && item.isStreaming;
  const [expanded, setExpanded] = useState(streaming);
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
        onClick={() => setExpanded((v) => !v)}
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
        <div className="mt-1.5 whitespace-pre-wrap border-l-2 border-[var(--border-subtle)] pl-2.5 text-[12.5px] leading-relaxed text-[var(--ink-muted)]">
          {item.text}
        </div>
      )}
    </div>
  );
});

const ToolCallRow = memo(function ToolCallRow({
  item,
  compact = false,
  forceSettled = false,
}: {
  item: Extract<ChatItem, { kind: 'tool_call' }>;
  compact?: boolean;
  forceSettled?: boolean;
}) {
  const [expanded, setExpanded] = useState(false);
  const terminal = forceSettled || isTerminalToolStatus(item.status);
  const failed = isFailedToolStatus(item.status);
  const isCmd = /command|shell|bash|exec|run/i.test(item.toolName);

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
        onClick={() => setExpanded((v) => !v)}
        className="flex w-full items-center gap-2 text-left text-[12.5px]"
      >
        {!terminal ? (
          <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]" />
        ) : failed ? (
          <XCircle className="h-3.5 w-3.5 shrink-0 text-[var(--danger)]" />
        ) : (
          <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-[var(--ok)]" />
        )}
        {isCmd ? (
          <Terminal className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
        ) : (
          <Wrench className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
        )}
        <span className="truncate font-medium text-[var(--ink-primary)]">
          {item.title || item.toolName}
        </span>
        {item.title && item.toolName && item.title !== item.toolName && (
          <span className="hidden shrink-0 rounded-md bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-faint)] sm:inline">
            {item.toolName}
          </span>
        )}
        <span className="ml-auto shrink-0 text-[var(--ink-faint)]">
          {expanded ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
        </span>
      </button>

      {expanded && (
        <div className="mt-2 space-y-2 border-t border-[var(--border-subtle)] pt-2 font-mono text-[11.5px]">
          {item.inputSummary && (
            <div>
              <div className="mb-0.5 font-sans text-[10.5px] font-medium uppercase tracking-wider text-[var(--ink-faint)]">
                Input
              </div>
              <pre className="m-0 max-h-40 overflow-auto rounded-xl bg-[var(--bg-code)] p-2.5 text-[var(--ink-secondary)]">
                {item.inputSummary}
              </pre>
            </div>
          )}
          {item.output && (
            <div>
              <div className="mb-0.5 font-sans text-[10.5px] font-medium uppercase tracking-wider text-[var(--ink-faint)]">
                Output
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
        <span className="text-[11px] text-[var(--ink-muted)]">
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
}: {
  item: Extract<ChatItem, { kind: 'diff_snippet' }>;
}) {
  return (
    <div className="my-2 overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)]">
      <div className="flex items-center gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)]">
        <FileCode2 className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
        <span className="font-mono text-[11.5px]">{item.path || 'Patch'}</span>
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
