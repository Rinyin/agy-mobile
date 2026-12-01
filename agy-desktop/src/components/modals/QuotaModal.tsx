import { Coins, RefreshCw, Sparkles } from 'lucide-react';
import { useAppStore } from '../../state/useAppStore';
import { formatCountdown } from '../../utils/format';
import { ModalShell } from './EcosystemModal';

export function QuotaModal() {
  const quota = useAppStore((s) => s.quota);
  const loading = useAppStore((s) => s.quotaLoading);
  const refreshQuota = useAppStore((s) => s.refreshQuota);
  const setActiveModal = useAppStore((s) => s.setActiveModal);

  return (
    <ModalShell
      title="Quota & AI Credits"
      subtitle="Live remaining capacity reported by official agy /usage and /credits"
      onClose={() => setActiveModal(null)}
      maxWidth="max-w-xl"
      headerExtra={
        <button
          type="button"
          disabled={loading}
          onClick={() => void refreshQuota(true)}
          className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)] disabled:opacity-50"
        >
          <RefreshCw className={`h-3 w-3 ${loading ? 'animate-spin' : ''}`} />
          Force Refresh
        </button>
      }
    >
      {!quota ? (
        <div className="py-10 text-center text-[13px] text-[var(--ink-muted)]">
          {loading ? 'Querying official agy quota…' : 'No quota snapshot loaded yet.'}
        </div>
      ) : !quota.available ? (
        <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4 text-[12.5px] text-[var(--ink-muted)]">
          {quota.unavailable_reason || 'Quota information is currently unavailable.'}
        </div>
      ) : (
        <div className="space-y-4">
          {/* Tier & Credits Summary Strip */}
          <div className="grid grid-cols-2 gap-3">
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
              <div className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
                <Sparkles className="h-3.5 w-3.5 text-[var(--accent)]" />
                Subscription Tier
              </div>
              <div className="mt-1 text-[15px] font-semibold text-[var(--ink-primary)]">
                {quota.tier?.name || 'Antigravity Standard'}
              </div>
            </div>

            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
              <div className="flex items-center gap-1.5 text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
                <Coins className="h-3.5 w-3.5 text-[var(--warn)]" />
                AI Credits Balance
              </div>
              <div className="mt-1 font-mono text-[15px] font-semibold text-[var(--ink-primary)]">
                {quota.credits.available
                  ? quota.credits.remaining_credits.toLocaleString()
                  : 'N/A'}
              </div>
            </div>
          </div>

          {/* Model Quota Groups */}
          {quota.groups.map((grp) => (
            <div
              key={grp.name}
              className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4"
            >
              <div className="mb-3 flex items-baseline justify-between">
                <span className="text-[13px] font-semibold text-[var(--ink-primary)]">
                  {grp.name}
                </span>
                {grp.description && (
                  <span className="text-[11.5px] text-[var(--ink-muted)]">{grp.description}</span>
                )}
              </div>

              <div className="space-y-3">
                {grp.buckets.map((b) => {
                  const pct =
                    b.remaining_percent > 0
                      ? Math.min(100, b.remaining_percent)
                      : Math.min(100, Math.round(b.remaining_fraction * 1000) / 10);
                  const barColor =
                    pct < 20
                      ? 'bg-[var(--danger)]'
                      : pct < 45
                        ? 'bg-[var(--warn)]'
                        : 'bg-[var(--ok)]';
                  return (
                    <div key={b.id || b.name}>
                      <div className="mb-1 flex items-center justify-between text-[12px]">
                        <span className="font-medium text-[var(--ink-secondary)]">
                          {b.name || b.window}
                        </span>
                        <span className="flex items-center gap-2 font-mono text-[11.5px]">
                          <span className="font-semibold text-[var(--ink-primary)]">
                            {pct.toFixed(pct < 10 ? 1 : 0)}% left
                          </span>
                          {b.reset_time && (
                            <span className="text-[11px] text-[var(--ink-faint)]">
                              resets in {formatCountdown(b.reset_time)}
                            </span>
                          )}
                        </span>
                      </div>
                      <div className="h-2 w-full overflow-hidden rounded-full bg-[var(--bg-surface-hover)]">
                        <div
                          className={`h-full rounded-full transition-all ${barColor}`}
                          style={{ width: `${pct}%` }}
                        />
                      </div>
                    </div>
                  );
                })}
              </div>
            </div>
          ))}
        </div>
      )}
    </ModalShell>
  );
}
