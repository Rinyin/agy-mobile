import { Coins, RefreshCw, Sparkles } from 'lucide-react';
import { useAppStore } from '../../state/useAppStore';
import { formatCountdown } from '../../utils/format';
import { ModalShell } from './EcosystemModal';

function formatResetText(iso: string): string {
  const countdown = formatCountdown(iso);
  if (!countdown) return '';
  if (countdown === '即将') return '即将重置';
  return `将在 ${countdown} 后重置`;
}

export function QuotaModal() {
  const quota = useAppStore((s) => s.quota);
  const loading = useAppStore((s) => s.quotaLoading);
  const refreshQuota = useAppStore((s) => s.refreshQuota);
  const setActiveModal = useAppStore((s) => s.setActiveModal);

  return (
    <ModalShell
      title="配额与 AI Credits"
      subtitle="通过官方 agy /usage 与 /credits 命令查询当前实时剩余额度"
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
          强制刷新
        </button>
      }
    >
      {!quota ? (
        <div className="py-10 text-center text-[13px] text-[var(--ink-muted)]">
          {loading ? '正在查询官方 agy 配额…' : '尚未加载配额快照。'}
        </div>
      ) : !quota.available ? (
        <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4 text-[12.5px] text-[var(--ink-muted)]">
          {quota.unavailable_reason || '当前无法获取配额信息。'}
        </div>
      ) : (
        <div className="space-y-4">
          {/* Tier & Credits Summary Strip */}
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <div className="min-w-0 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
              <div className="flex items-center gap-1.5 text-[11px] font-semibold tracking-wider text-[var(--ink-faint)]">
                <Sparkles className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                <span className="truncate">订阅方案</span>
              </div>
              <div className="mt-1 truncate text-[15px] font-semibold text-[var(--ink-primary)]">
                {quota.tier?.name || 'Antigravity Standard'}
              </div>
            </div>

            <div className="min-w-0 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-3.5">
              <div className="flex items-center gap-1.5 text-[11px] font-semibold tracking-wider text-[var(--ink-faint)]">
                <Coins className="h-3.5 w-3.5 shrink-0 text-[var(--warn)]" />
                <span className="truncate">AI Credits 余额</span>
              </div>
              <div className="mt-1 truncate font-mono text-[15px] font-semibold tabular-nums text-[var(--ink-primary)]">
                {quota.credits.available
                  ? quota.credits.remaining_credits.toLocaleString()
                  : '暂无'}
              </div>
            </div>
          </div>

          {/* Model Quota Groups */}
          {quota.groups.map((grp) => (
            <div
              key={grp.name}
              className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-4"
            >
              <div className="mb-3 flex flex-wrap items-baseline justify-between gap-2">
                <span className="min-w-0 truncate text-[13px] font-semibold text-[var(--ink-primary)]">
                  {grp.name}
                </span>
                {grp.description && (
                  <span className="min-w-0 truncate text-[11.5px] text-[var(--ink-muted)]">
                    {grp.description}
                  </span>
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
                  const resetText = b.reset_time ? formatResetText(b.reset_time) : '';
                  return (
                    <div key={b.id || b.name}>
                      <div className="mb-1 flex items-center justify-between gap-2 text-[12px]">
                        <span className="min-w-0 truncate font-medium text-[var(--ink-secondary)]">
                          {b.name || b.window}
                        </span>
                        <span className="flex shrink-0 items-center gap-2 font-mono text-[11.5px] tabular-nums">
                          <span className="font-semibold text-[var(--ink-primary)]">
                            {pct.toFixed(pct < 10 ? 1 : 0)}% 剩余
                          </span>
                          {resetText && (
                            <span className="text-[11px] text-[var(--ink-faint)]">{resetText}</span>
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
