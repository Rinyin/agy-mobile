import { AlertCircle, AlertTriangle, CheckCircle2, Info, X } from 'lucide-react';
import { useAppStore } from '../state/useAppStore';

export function ToastHost() {
  const toasts = useAppStore((s) => s.toasts);
  const dismissToast = useAppStore((s) => s.dismissToast);

  if (toasts.length === 0) return null;

  return (
    <div
      data-testid="toast-host"
      role="status"
      aria-live="polite"
      className="pointer-events-none fixed top-14 right-4 z-50 flex max-w-[360px] flex-col items-end gap-2"
    >
      {toasts.map((t) => {
        const isCompactPill = !t.detail;
        return (
          <div
            key={t.id}
            onClick={() => dismissToast(t.id)}
            className={`pointer-events-auto flex cursor-pointer items-center gap-2 border border-[var(--border-subtle)] bg-[var(--bg-surface)]/92 text-[12px] shadow-[var(--shadow-popover)] backdrop-blur-md transition hover:border-[var(--border-strong)] ${
              isCompactPill
                ? 'rounded-full px-3.5 py-2'
                : 'w-full max-w-[340px] items-start rounded-2xl px-3.5 py-2.5'
            }`}
          >
            {t.kind === 'success' ? (
              <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-[var(--ok)]" />
            ) : t.kind === 'error' ? (
              <AlertCircle className="h-3.5 w-3.5 shrink-0 text-[var(--danger)]" />
            ) : t.kind === 'warning' ? (
              <AlertTriangle className="h-3.5 w-3.5 shrink-0 text-[var(--warn)]" />
            ) : (
              <Info className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
            )}
            <div className="min-w-0 flex-1">
              <div className="truncate font-medium leading-snug text-[var(--ink-primary)]">
                {t.title}
              </div>
              {t.detail && (
                <div className="mt-0.5 text-[11px] leading-snug text-[var(--ink-muted)]">
                  {t.detail}
                </div>
              )}
            </div>
            <button
              type="button"
              aria-label="Dismiss notification"
              onClick={(e) => {
                e.stopPropagation();
                dismissToast(t.id);
              }}
              className="rounded-full p-0.5 text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <X className="h-3 w-3" />
            </button>
          </div>
        );
      })}
    </div>
  );
}
