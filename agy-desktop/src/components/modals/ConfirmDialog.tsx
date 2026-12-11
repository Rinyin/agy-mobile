import { useEffect, useId, useRef } from 'react';
import { AlertTriangle, X } from 'lucide-react';
import { isImeComposing } from '../../lib/ime';
import { useFocusTrap } from '../../lib/useFocusTrap';

export interface ConfirmDialogProps {
  open: boolean;
  title: string;
  description?: string;
  detail?: string;
  confirmLabel: string;
  cancelLabel?: string;
  destructive?: boolean;
  busy?: boolean;
  onConfirm: () => void | Promise<void>;
  onCancel: () => void;
}

export function ConfirmDialog({
  open,
  title,
  description,
  detail,
  confirmLabel,
  cancelLabel = '取消',
  destructive = false,
  busy = false,
  onConfirm,
  onCancel,
}: ConfirmDialogProps) {
  const titleId = useId();
  const descId = useId();
  const dialogRef = useRef<HTMLDivElement>(null);
  const cancelBtnRef = useRef<HTMLButtonElement>(null);

  useFocusTrap(dialogRef, open);

  // Focus Cancel by default so an accidental Enter never confirms a destructive action.
  useEffect(() => {
    if (!open) return;
    const rafId = requestAnimationFrame(() => {
      cancelBtnRef.current?.focus();
    });
    return () => cancelAnimationFrame(rafId);
  }, [open]);

  // Capture Escape cleanly so cancelling does not bubble to other handlers.
  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (isImeComposing(e)) return;
      if (e.key === 'Escape' && !busy) {
        e.preventDefault();
        e.stopPropagation();
        onCancel();
      }
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [open, busy, onCancel]);

  if (!open) return null;

  return (
    <div
      className="fixed inset-0 z-[60] flex items-center justify-center bg-[var(--bg-overlay)] p-4 backdrop-blur-[2px]"
      onMouseDown={(e) => {
        if (e.target === e.currentTarget && !busy) onCancel();
      }}
    >
      <div
        ref={dialogRef}
        tabIndex={-1}
        role="alertdialog"
        aria-modal="true"
        aria-labelledby={titleId}
        aria-describedby={description ? descId : undefined}
        className="w-full max-w-md overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)] focus:outline-none"
      >
        <div className="flex items-start gap-3 px-5 pt-5 pb-4">
          <span
            className={`mt-0.5 flex h-8 w-8 shrink-0 items-center justify-center rounded-xl ${
              destructive
                ? 'bg-[var(--danger-soft)] text-[var(--danger)]'
                : 'bg-[var(--warn-soft)] text-[var(--warn)]'
            }`}
          >
            <AlertTriangle className="h-4 w-4" strokeWidth={1.85} />
          </span>

          <div className="min-w-0 flex-1">
            <h2 id={titleId} className="m-0 text-[14.5px] font-semibold text-[var(--ink-primary)]">
              {title}
            </h2>
            {description && (
              <p id={descId} className="mt-1.5 mb-0 text-[12.5px] leading-relaxed text-[var(--ink-secondary)]">
                {description}
              </p>
            )}
            {detail && (
              <div className="mt-2 truncate rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1.5 font-mono text-[11.5px] text-[var(--ink-muted)]">
                {detail}
              </div>
            )}
          </div>

          <button
            type="button"
            disabled={busy}
            onClick={onCancel}
            aria-label="关闭确认弹窗"
            className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-40"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/55 px-5 py-3">
          <button
            ref={cancelBtnRef}
            type="button"
            disabled={busy}
            onClick={onCancel}
            className="rounded-lg border border-[var(--border-card)] bg-[var(--bg-surface)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-50"
          >
            {cancelLabel}
          </button>
          <button
            type="button"
            disabled={busy}
            onClick={() => void onConfirm()}
            className={`rounded-lg px-3.5 py-1.5 text-[12px] font-medium transition hover:opacity-90 disabled:opacity-50 ${
              destructive
                ? 'bg-[var(--danger)] text-white'
                : 'bg-[var(--ink-primary)] text-[var(--bg-surface)]'
            }`}
          >
            {busy ? '处理中…' : confirmLabel}
          </button>
        </div>
      </div>
    </div>
  );
}
