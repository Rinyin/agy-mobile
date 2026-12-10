import { useState, type DragEvent } from 'react';
import {
  ChevronDown,
  ChevronUp,
  GripVertical,
  PauseCircle,
  Pencil,
  Play,
  Send,
  Trash2,
  X,
  Zap,
} from 'lucide-react';
import type { QueuedPromptItem } from '../types/models';

/**
 * Attached pullout tray for per-thread queued prompts.
 * - Recessed pullout layout & parked-queue head action emphasis adapted from
 *   anomalyco/opencode (`packages/app/src/session/composer/queue-panel.tsx` @ 8bffead6, MIT).
 * - `QUEUE_VISIBLE_ROWS = 3` collapse behavior & pointer-down focus preservation adapted from
 *   pingdotgg/t3code (`apps/web/src/components/chat/QueuedRunsControl.tsx` @ 37abfb40, MIT).
 */

export const QUEUE_VISIBLE_ROWS = 3;

export interface TrayQueueItem extends QueuedPromptItem {
  isLocal: boolean;
}

interface QueuedRunsTrayProps {
  items: readonly TrayQueueItem[];
  isRunning: boolean;
  isParked: boolean;
  editingQueueId: string | null;
  promotingQueueId: string | null;
  onPromote: (queueId: string) => void;
  onEdit: (item: TrayQueueItem) => void;
  onRemove: (item: TrayQueueItem) => void;
  onReorderLocal: (fromLocalIndex: number, toLocalIndex: number) => void;
  onResume: () => void;
  onClearAll: () => void;
}

export function QueuedRunsTray({
  items,
  isRunning,
  isParked,
  editingQueueId,
  promotingQueueId,
  onPromote,
  onEdit,
  onRemove,
  onReorderLocal,
  onResume,
  onClearAll,
}: QueuedRunsTrayProps) {
  const [showAll, setShowAll] = useState(false);
  const [draggedLocalIdx, setDraggedLocalIdx] = useState<number | null>(null);
  const [dropTargetLocalIdx, setDropTargetLocalIdx] = useState<number | null>(null);

  if (items.length === 0) return null;

  const isCollapsed = !showAll && items.length > QUEUE_VISIBLE_ROWS;
  const visibleItems = isCollapsed ? items.slice(0, QUEUE_VISIBLE_ROWS - 1) : items;

  const localIndexById = new Map<string, number>();
  let localCount = 0;
  for (const item of items) {
    if (item.isLocal) {
      localIndexById.set(item.queue_id, localCount);
      localCount += 1;
    }
  }

  const handleDragStart = (e: DragEvent<HTMLDivElement>, localIdx: number) => {
    setDraggedLocalIdx(localIdx);
    e.dataTransfer.effectAllowed = 'move';
    e.dataTransfer.setData('text/plain', String(localIdx));
  };

  const handleDragOver = (e: DragEvent<HTMLDivElement>, localIdx: number) => {
    if (draggedLocalIdx === null || draggedLocalIdx === localIdx) return;
    e.preventDefault();
    e.dataTransfer.dropEffect = 'move';
    if (dropTargetLocalIdx !== localIdx) {
      setDropTargetLocalIdx(localIdx);
    }
  };

  const handleDrop = (e: DragEvent<HTMLDivElement>, targetLocalIdx: number) => {
    e.preventDefault();
    const fromIdx = draggedLocalIdx;
    setDraggedLocalIdx(null);
    setDropTargetLocalIdx(null);
    if (fromIdx !== null && fromIdx !== targetLocalIdx) {
      onReorderLocal(fromIdx, targetLocalIdx);
    }
  };

  const resetDrag = () => {
    setDraggedLocalIdx(null);
    setDropTargetLocalIdx(null);
  };

  return (
    <div
      data-testid="queued-prompts-strip"
      className="relative z-0 mx-3 -mb-3.5 rounded-t-[18px] border border-b-0 border-[var(--border-card)] bg-[var(--bg-surface-subtle)] px-2 pt-1.5 pb-[16px]"
    >
      {/* Compact pullout header + inline paused bar */}
      <div className="mb-1 flex items-center justify-between gap-2 px-1.5 text-[11px]">
        <div className="flex min-w-0 items-center gap-1.5">
          <span className="font-medium text-[var(--ink-secondary)]">
            待发送队列
          </span>
          <span className="rounded-full bg-[var(--bg-surface-active)] px-1.5 py-px font-mono text-[10px] tabular-nums text-[var(--ink-muted)]">
            {items.length}
          </span>
          {isParked && (
            <div
              data-testid="queue-paused-bar"
              className="inline-flex items-center gap-1 rounded-full bg-[var(--warn-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--warn)]"
            >
              <PauseCircle className="h-3 w-3 shrink-0" />
              <span>已暂停</span>
              <span className="opacity-45">·</span>
              <button
                type="button"
                onPointerDown={(e) => e.preventDefault()}
                onClick={onResume}
                className="inline-flex items-center gap-0.5 underline-offset-2 hover:underline"
              >
                <Play className="h-2.5 w-2.5 fill-current" />
                <span>继续</span>
              </button>
              <span className="opacity-45">/</span>
              <button
                type="button"
                onPointerDown={(e) => e.preventDefault()}
                onClick={onClearAll}
                className="inline-flex items-center gap-0.5 text-[var(--danger)] underline-offset-2 hover:underline"
              >
                <Trash2 className="h-2.5 w-2.5" />
                <span>清空</span>
              </button>
            </div>
          )}
        </div>

        <span className="hidden shrink-0 whitespace-nowrap text-[10.5px] text-[var(--ink-faint)] sm:inline">
          {editingQueueId
            ? '编辑排队项 · Enter 保存 · Esc 取消'
            : isRunning
              ? 'Alt+↑ 编辑 · Ctrl+Enter 立即发 #1'
              : 'Alt+↑ 编辑末尾 · Ctrl+Enter 发 #1'}
        </span>
      </div>

      {/* Scrollable queued rows */}
      <div
        className={`space-y-0.5 ${
          showAll && items.length > QUEUE_VISIBLE_ROWS
            ? 'max-h-[148px] overflow-y-auto pr-0.5'
            : ''
        }`}
        style={
          showAll && items.length > QUEUE_VISIBLE_ROWS
            ? {
                maskImage:
                  'linear-gradient(to bottom, transparent 0px, #000 8px, #000 calc(100% - 8px), transparent 100%)',
                WebkitMaskImage:
                  'linear-gradient(to bottom, transparent 0px, #000 8px, #000 calc(100% - 8px), transparent 100%)',
              }
            : undefined
        }
      >
        {visibleItems.map((item, idx) => {
          const localIdx = localIndexById.get(item.queue_id);
          const canReorder = localIdx !== undefined && localCount > 1;
          const isEditing = editingQueueId === item.queue_id;
          const isPromoting = promotingQueueId === item.queue_id;
          const isDropTarget = localIdx !== undefined && dropTargetLocalIdx === localIdx;
          const emphasizeHeadAction = idx === 0 && (isParked || !isRunning);

          return (
            <div
              key={item.queue_id}
              draggable={canReorder && !isEditing}
              onDragStart={localIdx !== undefined && canReorder ? (e) => handleDragStart(e, localIdx) : undefined}
              onDragOver={localIdx !== undefined && canReorder ? (e) => handleDragOver(e, localIdx) : undefined}
              onDrop={localIdx !== undefined && canReorder ? (e) => handleDrop(e, localIdx) : undefined}
              onDragEnd={resetDrag}
              className={`group flex items-center justify-between gap-2 rounded-xl border px-2 py-1 text-[12px] transition ${
                isDropTarget
                  ? 'border-[var(--accent)] bg-[var(--accent-soft)]/50'
                  : isEditing
                    ? 'border-[var(--accent)]/40 bg-[var(--accent-soft)]/70'
                    : 'border-transparent hover:bg-[var(--bg-surface-hover)]/85'
              } ${draggedLocalIdx !== null && draggedLocalIdx === localIdx ? 'opacity-50' : ''}`}
            >
              <div className="flex min-w-0 flex-1 items-center gap-1.5">
                {canReorder ? (
                  <GripVertical
                    className="h-3.5 w-3.5 shrink-0 cursor-grab text-[var(--ink-faint)] opacity-55 transition group-hover:opacity-100 active:cursor-grabbing"
                    aria-hidden="true"
                  />
                ) : (
                  <span className="w-1 shrink-0" aria-hidden="true" />
                )}
                <span className="shrink-0 font-mono text-[10.5px] tabular-nums text-[var(--ink-faint)]">
                  #{idx + 1}
                </span>
                <button
                  type="button"
                  onPointerDown={(e) => e.preventDefault()}
                  onClick={() => onEdit(item)}
                  title={`${item.text}（点击编辑）`}
                  className="min-w-0 flex-1 truncate text-left text-[var(--ink-secondary)] transition hover:text-[var(--ink-primary)]"
                >
                  {item.text}
                </button>
                {isEditing && (
                  <span className="shrink-0 rounded-full bg-[var(--accent-soft)] px-1.5 py-px text-[10px] font-medium text-[var(--accent-ink)]">
                    编辑中
                  </span>
                )}
              </div>

              <div className="flex shrink-0 items-center gap-0.5">
                {canReorder && localIdx !== undefined && (
                  <div className="flex items-center opacity-0 transition group-focus-within:opacity-100 group-hover:opacity-100">
                    <button
                      type="button"
                      disabled={localIdx === 0}
                      onPointerDown={(e) => e.preventDefault()}
                      onClick={() => onReorderLocal(localIdx, localIdx - 1)}
                      title="上移"
                      aria-label="Move queued prompt up"
                      className="flex h-5 w-5 items-center justify-center rounded-md text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)] disabled:opacity-30"
                    >
                      <ChevronUp className="h-3 w-3" />
                    </button>
                    <button
                      type="button"
                      disabled={localIdx === localCount - 1}
                      onPointerDown={(e) => e.preventDefault()}
                      onClick={() => onReorderLocal(localIdx, localIdx + 1)}
                      title="下移"
                      aria-label="Move queued prompt down"
                      className="flex h-5 w-5 items-center justify-center rounded-md text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)] disabled:opacity-30"
                    >
                      <ChevronDown className="h-3 w-3" />
                    </button>
                  </div>
                )}

                <button
                  type="button"
                  onPointerDown={(e) => e.preventDefault()}
                  onClick={() => onEdit(item)}
                  title="编辑排队消息"
                  aria-label="Edit queued prompt"
                  className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--ink-faint)] opacity-0 transition hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)] group-focus-within:opacity-100 group-hover:opacity-100"
                >
                  <Pencil className="h-3 w-3" />
                </button>

                <button
                  type="button"
                  data-testid={`send-queued-now-${item.queue_id}`}
                  disabled={promotingQueueId !== null}
                  onPointerDown={(e) => e.preventDefault()}
                  onClick={() => onPromote(item.queue_id)}
                  title={
                    idx === 0
                      ? isRunning
                        ? '立即插话发送队首 #1 (Ctrl+Enter)'
                        : '立即发送队首 #1 (Ctrl+Enter)'
                      : isRunning
                        ? '插话并立即发送'
                        : '立即发送'
                  }
                  className={`inline-flex h-6 items-center gap-1 rounded-full px-2 text-[11px] font-medium transition disabled:opacity-50 ${
                    emphasizeHeadAction
                      ? 'bg-[var(--ink-primary)] text-[var(--bg-surface)] hover:opacity-90'
                      : 'border border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)] hover:bg-[var(--bg-surface-active)]'
                  }`}
                >
                  {isRunning ? (
                    <Zap className="h-2.5 w-2.5" />
                  ) : (
                    <Send className="h-2.5 w-2.5" />
                  )}
                  <span>{isPromoting ? '发送中…' : '立即发送'}</span>
                </button>

                <button
                  type="button"
                  onPointerDown={(e) => e.preventDefault()}
                  onClick={() => onRemove(item)}
                  title="取消排队消息"
                  aria-label="Cancel queued prompt"
                  className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--ink-faint)] transition hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              </div>
            </div>
          );
        })}
      </div>

      {items.length > QUEUE_VISIBLE_ROWS && (
        <button
          type="button"
          onPointerDown={(e) => e.preventDefault()}
          onClick={() => setShowAll((prev) => !prev)}
          className="mt-1 flex w-full items-center justify-center gap-1 rounded-lg py-0.5 text-[11px] font-medium text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          {showAll ? (
            <>
              <ChevronUp className="h-3 w-3" />
              <span>收起队列</span>
            </>
          ) : (
            <>
              <ChevronDown className="h-3 w-3" />
              <span>展开全部 {items.length} 条排队消息</span>
            </>
          )}
        </button>
      )}
    </div>
  );
}
