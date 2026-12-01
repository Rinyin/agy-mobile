import { AlertCircle, CheckCircle2, Info, X } from 'lucide-react';
import { useAppStore } from '../state/useAppStore';

export function ToastHost() {
  const toasts = useAppStore((s) => s.toasts);
  const dismissToast = useAppStore((s) => s.dismissToast);

  if (toasts.length === 0) return null;

  return (
    <div className="pointer-events-none fixed bottom-4 right-4 z-50 flex flex-col gap-2">
      {toasts.map((t) => (
        <div
          key={t.id}
          className="pointer-events-auto flex w-80 items-start gap-2.5 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3.5 py-2.5 text-[12.5px] shadow-[var(--shadow-popover)]"
        >
          {t.kind === 'success' ? (
            <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0 text-[var(--ok)]" />
          ) : t.kind === 'error' ? (
            <AlertCircle className="mt-0.5 h-4 w-4 shrink-0 text-[var(--danger)]" />
          ) : (
            <Info className="mt-0.5 h-4 w-4 shrink-0 text-[var(--accent)]" />
          )}
          <div className="min-w-0 flex-1">
            <div className="font-medium text-[var(--ink-primary)]">{t.title}</div>
            {t.detail && <div className="mt-0.5 text-[11.5px] text-[var(--ink-muted)]">{t.detail}</div>}
          </div>
          <button
            type="button"
            onClick={() => dismissToast(t.id)}
            className="rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--ink-primary)]"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      ))}
    </div>
  );
}
