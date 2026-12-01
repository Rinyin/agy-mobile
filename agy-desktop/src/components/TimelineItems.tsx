import { memo, useState } from 'react';
import {
  AlertCircle,
  Brain,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  Circle,
  FileCode2,
  FileText,
  Image as ImageIcon,
  Info,
  ListChecks,
  Loader2,
  Terminal,
  Wrench,
  XCircle,
} from 'lucide-react';
import {
  formatOperationSummary,
  isFailedToolStatus,
  isTerminalToolStatus,
} from '../state/chatAccumulator';
import type { AttachmentSummary, ChatItem, ChatTimelineEntry } from '../types/models';
import { formatBytes } from '../utils/format';
import { MarkdownBlock } from './MarkdownBlock';

interface TimelineEntryProps {
  entry: ChatTimelineEntry;
  onPreviewAttachment?: (att: AttachmentSummary) => void;
}

export const TimelineEntryView = memo(function TimelineEntryView({
  entry,
  onPreviewAttachment,
}: TimelineEntryProps) {
  if (entry.type === 'operation_group') {
    return <OperationGroupRow group={entry} />;
  }
  return <SingleChatItem item={entry.item} onPreviewAttachment={onPreviewAttachment} />;
});

const SingleChatItem = memo(function SingleChatItem({
  item,
  onPreviewAttachment,
}: {
  item: ChatItem;
  onPreviewAttachment?: (att: AttachmentSummary) => void;
}) {
  switch (item.kind) {
    case 'user_message':
      return <UserMessageRow item={item} onPreviewAttachment={onPreviewAttachment} />;
    case 'agent_message':
      return <AgentMessageRow item={item} />;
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
}: {
  item: Extract<ChatItem, { kind: 'user_message' }>;
  onPreviewAttachment?: (att: AttachmentSummary) => void;
}) {
  return (
    <div className="flex justify-end py-2">
      <div className="max-w-[85%] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-4 py-2.5 text-[14px] leading-[1.6] text-[var(--ink-primary)] shadow-[var(--shadow-card)]">
        {item.text && <div className="whitespace-pre-wrap break-words">{item.text}</div>}
        {item.attachments.length > 0 && (
          <div className="mt-2 flex flex-wrap gap-1.5">
            {item.attachments.map((att) => (
              <button
                key={att.attachment_id || att.filename}
                type="button"
                onClick={() => onPreviewAttachment?.(att)}
                className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 py-1 text-[11.5px] text-[var(--ink-secondary)] transition hover:border-[var(--border-strong)] hover:text-[var(--ink-primary)]"
              >
                {att.kind === 'image' || att.mime_type.startsWith('image/') ? (
                  <ImageIcon className="h-3.5 w-3.5 text-[var(--accent)]" />
                ) : (
                  <FileText className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
                )}
                <span className="max-w-[160px] truncate">{att.filename || 'Attachment'}</span>
                {att.size > 0 && (
                  <span className="text-[10.5px] text-[var(--ink-faint)]">
                    {formatBytes(att.size)}
                  </span>
                )}
              </button>
            ))}
          </div>
        )}
      </div>
    </div>
  );
});

const AgentMessageRow = memo(function AgentMessageRow({
  item,
}: {
  item: Extract<ChatItem, { kind: 'agent_message' }>;
}) {
  return (
    <div className="py-2">
      <MarkdownBlock text={item.text} />
      {item.isStreaming && (
        <span
          aria-label="Streaming"
          className="ml-1 inline-block h-3.5 w-1.5 translate-y-0.5 rounded-sm bg-[var(--accent)] agy-pulse"
        />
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
  const summary = formatOperationSummary(group.items, group.isActive, hasFailure);

  return (
    <div className="my-1.5 overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/75">
      <button
        type="button"
        onClick={() => setUserToggled(!expanded)}
        className="flex w-full items-center gap-2 px-3 py-2 text-left text-[12.5px] transition hover:bg-[var(--bg-surface-hover)]/60"
      >
        {group.isActive ? (
          <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]" />
        ) : hasFailure ? (
          <AlertCircle className="h-3.5 w-3.5 shrink-0 text-[var(--danger)]" />
        ) : (
          <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-[var(--ok)]" />
        )}
        <span
          className={`flex-1 truncate font-medium ${
            expanded || group.isActive ? 'text-[var(--ink-primary)]' : 'text-[var(--ink-muted)]'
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
        <div className="space-y-1.5 border-t border-[var(--border-subtle)] px-3 py-2.5">
          {group.items.map((sub) => {
            if (sub.kind === 'thought_block') {
              return <ThoughtRow key={sub.id} item={sub} compact />;
            }
            if (sub.kind === 'tool_call') {
              return <ToolCallRow key={sub.id} item={sub} compact />;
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
}: {
  item: Extract<ChatItem, { kind: 'thought_block' }>;
  compact?: boolean;
}) {
  const [expanded, setExpanded] = useState(item.isStreaming);
  const preview = item.text.replace(/\s+/g, ' ').trim();

  return (
    <div
      className={
        compact
          ? 'rounded-lg bg-[var(--bg-surface)]/70 px-2.5 py-1.5'
          : 'my-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2'
      }
    >
      <button
        type="button"
        onClick={() => setExpanded((v) => !v)}
        className="flex w-full items-center gap-2 text-left text-[12px] text-[var(--ink-muted)] hover:text-[var(--ink-primary)]"
      >
        <Brain
          className={`h-3.5 w-3.5 shrink-0 ${item.isStreaming ? 'agy-pulse text-[var(--accent)]' : 'text-[var(--ink-faint)]'}`}
          strokeWidth={1.75}
        />
        <span className="shrink-0 font-medium text-[var(--ink-secondary)]">
          {item.isStreaming ? 'Thinking…' : 'Thought'}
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
}: {
  item: Extract<ChatItem, { kind: 'tool_call' }>;
  compact?: boolean;
}) {
  const [expanded, setExpanded] = useState(false);
  const terminal = isTerminalToolStatus(item.status);
  const failed = isFailedToolStatus(item.status);
  const isCmd = /command|shell|bash|exec|run/i.test(item.toolName);

  return (
    <div
      className={
        compact
          ? 'rounded-lg border border-[var(--border-subtle)]/70 bg-[var(--bg-surface)] px-2.5 py-1.5'
          : 'my-1.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-2'
      }
    >
      <button
        type="button"
        onClick={() => setExpanded((v) => !v)}
        className="flex w-full items-center gap-2 text-left text-[12px]"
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
          <span className="hidden shrink-0 rounded bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 font-mono text-[10.5px] text-[var(--ink-faint)] sm:inline">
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
              <pre className="m-0 max-h-40 overflow-auto rounded-md bg-[var(--bg-code)] p-2 text-[var(--ink-secondary)]">
                {item.inputSummary}
              </pre>
            </div>
          )}
          {item.output && (
            <div>
              <div className="mb-0.5 font-sans text-[10.5px] font-medium uppercase tracking-wider text-[var(--ink-faint)]">
                Output
              </div>
              <pre className="m-0 max-h-52 overflow-auto rounded-md bg-[var(--bg-code)] p-2 text-[var(--ink-secondary)]">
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
          ? 'rounded-lg border border-[var(--border-subtle)]/70 bg-[var(--bg-surface)] px-3 py-2'
          : 'my-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3.5 py-2.5 shadow-[var(--shadow-card)]'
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
    <div className="my-2 overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)]">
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
    <pre className="m-0 max-h-56 overflow-auto bg-[var(--bg-code)] p-2 font-mono text-[11.5px] leading-[1.5]">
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
    <div className="my-2 flex items-start gap-2.5 rounded-xl border border-[var(--danger)]/30 bg-[var(--danger-soft)] px-3.5 py-2.5 text-[12.5px] text-[var(--danger)]">
      <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
      <div className="min-w-0">
        {item.errorCode && (
          <span className="mr-2 rounded bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[10.5px] font-semibold">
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
