import { memo, useState } from 'react';
import { ChevronDown, ChevronRight, ShieldAlert, ShieldCheck, Terminal } from 'lucide-react';
import type { PendingPermission } from '../types/models';
import { MiniDiffPreview } from './TimelineItems';

interface PermissionBarProps {
  permissions: PendingPermission[];
  onRespond: (perm: PendingPermission, optionId: string) => Promise<void>;
  onAllowAllInSession?: (perm: PendingPermission) => Promise<void>;
}

/**
 * Graded Permission Approval Bar:
 * - Clearly differentiates `low` vs `high` risk (fail-closed HIGH)
 * - Displays full command/path and collapsible/inline Diff preview
 * - Renders ALL dynamic ACP options without ever auto-timing out.
 */
export const PermissionBar = memo(function PermissionBar({
  permissions,
  onRespond,
  onAllowAllInSession,
}: PermissionBarProps) {
  const [submittingId, setSubmittingId] = useState<string | null>(null);
  const [diffExpanded, setDiffExpanded] = useState(false);

  if (permissions.length === 0) return null;
  const current = permissions[0];
  const isHigh = current.risk_level === 'high';

  const handleChoose = async (optionId: string) => {
    if (submittingId) return;
    setSubmittingId(optionId);
    try {
      await onRespond(current, optionId);
    } finally {
      setSubmittingId(null);
    }
  };

  const handleAllowAll = async () => {
    if (submittingId || !onAllowAllInSession) return;
    setSubmittingId('__allow_all__');
    try {
      await onAllowAllInSession(current);
    } finally {
      setSubmittingId(null);
    }
  };

  return (
    <div
      role="region"
      aria-label="Permission approval required"
      className={`mx-auto mb-2.5 w-full max-w-[780px] overflow-hidden rounded-2xl border bg-[var(--bg-surface)] shadow-[var(--shadow-composer)] ${
        isHigh ? 'border-[var(--warn)]/45' : 'border-[var(--border-strong)]'
      }`}
    >
      <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-2">
        <div className="flex min-w-0 items-center gap-2">
          {isHigh ? (
            <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--warn-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--warn)]">
              <ShieldAlert className="h-3 w-3" />
              High Risk
            </span>
          ) : (
            <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--ok-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--ok)]">
              <ShieldCheck className="h-3 w-3" />
              Low Risk
            </span>
          )}
          <span className="truncate text-[13px] font-semibold text-[var(--ink-primary)]">
            {current.title}
          </span>
        </div>
        {permissions.length > 1 && (
          <span className="shrink-0 rounded-full bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
            1 of {permissions.length} pending
          </span>
        )}
      </div>

      <div className="space-y-2 px-3.5 py-2.5">
        {current.summary && (
          <p className="m-0 text-[12.5px] text-[var(--ink-secondary)]">{current.summary}</p>
        )}

        {current.command_or_path && (
          <div className="flex items-center gap-2 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-code)] px-2.5 py-1.5 font-mono text-[12px] text-[var(--ink-primary)]">
            <Terminal className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
            <code className="overflow-x-auto whitespace-pre-wrap break-all">
              {current.command_or_path}
            </code>
          </div>
        )}

        {current.diff_preview && (
          <div className="overflow-hidden rounded-lg border border-[var(--border-subtle)]">
            <button
              type="button"
              onClick={() => setDiffExpanded((v) => !v)}
              className="flex w-full items-center gap-1.5 bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
            >
              {diffExpanded ? (
                <ChevronDown className="h-3.5 w-3.5" />
              ) : (
                <ChevronRight className="h-3.5 w-3.5" />
              )}
              <span>{diffExpanded ? 'Hide diff preview' : 'Inspect diff preview'}</span>
            </button>
            {diffExpanded && <MiniDiffPreview diff={current.diff_preview} />}
          </div>
        )}

        <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
          {onAllowAllInSession ? (
            <button
              type="button"
              disabled={submittingId !== null}
              onClick={() => void handleAllowAll()}
              title="Enable Allow All (Bypass) mode for this session and approve queued commands"
              className="inline-flex items-center gap-1.5 rounded-lg border border-[var(--warn)]/35 bg-[var(--warn-soft)] px-2.5 py-1.5 text-[11.5px] font-medium text-[var(--warn)] transition hover:brightness-95 disabled:opacity-50"
            >
              <ShieldCheck className="h-3.5 w-3.5" />
              <span>Allow All in Session</span>
            </button>
          ) : (
            <span />
          )}

          <div className="flex flex-wrap items-center justify-end gap-1.5">
            {current.options.map((opt) => {
              const isReject = /reject|deny|cancel/i.test(opt.kind || opt.option_id);
              const isPrimary = /allow_once|allow$/i.test(opt.kind || opt.option_id);
              return (
                <button
                  key={opt.option_id}
                  type="button"
                  disabled={submittingId !== null}
                  onClick={() => void handleChoose(opt.option_id)}
                  className={`rounded-lg px-3 py-1.5 text-[12px] font-medium transition disabled:opacity-50 ${
                    isPrimary
                      ? 'bg-[var(--ink-primary)] text-[var(--bg-surface)] hover:opacity-90'
                      : isReject
                        ? 'border border-[var(--danger)]/35 bg-[var(--danger-soft)] text-[var(--danger)] hover:brightness-95'
                        : 'border border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]'
                  }`}
                >
                  {opt.label}
                </button>
              );
            })}
          </div>
        </div>
      </div>
    </div>
  );
});
