import { memo, useEffect, useRef, useState } from 'react';
import {
  AlertTriangle,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ShieldAlert,
  ShieldCheck,
  Terminal,
} from 'lucide-react';
import type { PendingPermission, PermissionOption } from '../types/models';
import { MiniDiffPreview } from './TimelineItems';

interface PermissionBarProps {
  permissions: PendingPermission[];
  sessionId?: string;
  onRespond: (perm: PendingPermission, optionId: string) => Promise<void>;
  onAllowAllInSession?: (perm: PendingPermission) => Promise<void>;
}

type PendingAllowAllTarget =
  | { mode: 'session'; label: string }
  | { mode: 'option'; optionId: string; label: string };

function isSessionAllowAllOption(opt: PermissionOption): boolean {
  const token = `${opt.kind || ''} ${opt.option_id || ''}`;
  if (/(?:allow[_-]?always|allow[_-]?all|allow[_-]?session|\bbypass\b)/i.test(token)) {
    return true;
  }
  const label = (opt.label || '').trim().toLowerCase();
  return label === 'allow all in session' || label === 'allow always';
}

/**
 * Graded Permission Approval Bar:
 * - Clearly differentiates `low` vs `high` risk (fail-closed HIGH)
 * - Paginates queued approvals (`1 / N`) and resets `diffExpanded` + confirm step per `req_id`
 * - Deduplicates session-wide allow buttons and requires an explicit inline two-step
 *   confirmation (`Cancel`-focused, `Enter`-blocked) for both `onAllowAllInSession`
 *   and any ACP `allow_always` / session-wide allow option
 * - Surfaces ACP `_meta['agy.security.warning']` annotations and renders all dynamic options.
 */
export const PermissionBar = memo(function PermissionBar({
  permissions,
  sessionId,
  onRespond,
  onAllowAllInSession,
}: PermissionBarProps) {
  const [selectedReqId, setSelectedReqId] = useState<string | null>(null);
  const [submittingId, setSubmittingId] = useState<string | null>(null);
  const [diffExpanded, setDiffExpanded] = useState(false);
  const [pendingConfirm, setPendingConfirm] = useState<PendingAllowAllTarget | null>(null);
  const cancelConfirmBtnRef = useRef<HTMLButtonElement>(null);

  const matchedIdx = selectedReqId
    ? permissions.findIndex((p) => p.req_id === selectedReqId)
    : -1;
  const activeIndex = matchedIdx >= 0 ? matchedIdx : 0;
  const current = permissions[activeIndex] ?? null;
  const currentReqId = current?.req_id ?? null;

  useEffect(() => {
    setDiffExpanded(false);
    setPendingConfirm(null);
  }, [currentReqId]);

  useEffect(() => {
    if (pendingConfirm) {
      // Focus Cancel so an accidental Enter press cannot enable bypass mode.
      cancelConfirmBtnRef.current?.focus();
    }
  }, [pendingConfirm]);

  if (!current) return null;
  const isHigh = current.risk_level === 'high';
  const total = permissions.length;
  const sessionAllowOptions: PermissionOption[] = [];
  const regularOptions: PermissionOption[] = [];
  for (const opt of current.options) {
    if (isSessionAllowAllOption(opt)) {
      sessionAllowOptions.push(opt);
    } else {
      regularOptions.push(opt);
    }
  }
  const primaryAllowAllTarget: PendingAllowAllTarget | null = onAllowAllInSession
    ? { mode: 'session', label: 'Allow All in Session' }
    : sessionAllowOptions.length === 1
      ? {
          mode: 'option',
          optionId: sessionAllowOptions[0].option_id,
          label: sessionAllowOptions[0].label || 'Allow All in Session',
        }
      : null;
  // Only expose secondary ACP allow_always choices on the right when no single merged handler owns them;
  // every such button still flows through the identical two-step inline confirmation.
  const extraAllowAllOptions =
    !onAllowAllInSession && sessionAllowOptions.length > 1 ? sessionAllowOptions : [];

  const securityWarnings = Array.from(
    new Set(
      current.options
        .map((o) => o.security_warning?.trim())
        .filter((w): w is string => Boolean(w))
    )
  );

  const stepPage = (delta: -1 | 1) => {
    if (total <= 1) return;
    const nextIdx = (activeIndex + delta + total) % total;
    setSelectedReqId(permissions[nextIdx].req_id);
  };

  const handleChoose = async (optionId: string) => {
    if (submittingId) return;
    setPendingConfirm(null);
    setSubmittingId(optionId);
    try {
      await onRespond(current, optionId);
    } finally {
      setSubmittingId(null);
    }
  };

  const handleConfirmAllowAll = async () => {
    if (submittingId || !pendingConfirm) return;
    const target = pendingConfirm;
    setPendingConfirm(null);
    if (target.mode === 'session') {
      if (!onAllowAllInSession) return;
      setSubmittingId('__allow_all__');
      try {
        await onAllowAllInSession(current);
      } finally {
        setSubmittingId(null);
      }
      return;
    }
    setSubmittingId(target.optionId);
    try {
      await onRespond(current, target.optionId);
    } finally {
      setSubmittingId(null);
    }
  };

  return (
    <div
      role="region"
      aria-label="Permission approval required"
      data-approval-stack=""
      data-session-id={sessionId || current.session_id}
      className={`mx-auto mb-2 w-full max-w-[780px] overflow-hidden rounded-2xl border bg-[var(--bg-surface)] shadow-[var(--shadow-composer)] ${
        isHigh ? 'border-[var(--warn)]/45' : 'border-[var(--border-strong)]'
      }`}
    >
      <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3.5 py-1.5">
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
        {total > 1 && (
          <div
            data-testid="permission-pager"
            className="inline-flex shrink-0 items-center gap-0.5 rounded-full bg-[var(--bg-surface)] px-1 py-0.5 text-[11px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]"
          >
            <button
              type="button"
              aria-label="Previous permission"
              title="上一条待审批请求"
              onClick={() => stepPage(-1)}
              className="flex h-5 w-5 items-center justify-center rounded-full transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <ChevronLeft className="h-3 w-3" />
            </button>
            <span className="px-1 font-mono tabular-nums text-[var(--ink-secondary)]">
              {activeIndex + 1} / {total}
            </span>
            <button
              type="button"
              aria-label="Next permission"
              title="下一条待审批请求"
              onClick={() => stepPage(1)}
              className="flex h-5 w-5 items-center justify-center rounded-full transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <ChevronRight className="h-3 w-3" />
            </button>
          </div>
        )}
      </div>

      <div className="space-y-1.5 px-3.5 py-2">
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
              aria-expanded={diffExpanded}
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

        {securityWarnings.map((warning) => (
          <div
            key={warning}
            className="flex items-start gap-1.5 rounded-lg border border-[var(--warn)]/30 bg-[var(--warn-soft)] px-2.5 py-1.5 text-[11.5px] text-[var(--warn)]"
          >
            <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
            <span>{warning}</span>
          </div>
        ))}

        <div className="flex flex-wrap items-center justify-between gap-2 pt-0.5">
          {pendingConfirm ? (
            <div
              data-testid="allow-all-confirm"
              className="inline-flex flex-wrap items-center gap-1.5 rounded-lg border border-[var(--warn)]/45 bg-[var(--warn-soft)] px-2.5 py-1 text-[11.5px] text-[var(--warn)]"
            >
              <span className="font-medium">
                {pendingConfirm.mode === 'session'
                  ? '允许本会话后续全部操作？'
                  : `确认启用「${pendingConfirm.label}」？`}
              </span>
              <button
                ref={cancelConfirmBtnRef}
                type="button"
                onClick={() => setPendingConfirm(null)}
                className="rounded-md bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] transition hover:text-[var(--ink-primary)]"
              >
                Cancel
              </button>
              <button
                type="button"
                disabled={submittingId !== null}
                onKeyDown={(e) => {
                  if (e.key === 'Enter') e.preventDefault();
                }}
                onClick={() => void handleConfirmAllowAll()}
                className="rounded-md bg-[var(--warn)] px-2 py-0.5 text-[11px] font-semibold text-white transition hover:brightness-95 disabled:opacity-50"
              >
                Confirm Allow All
              </button>
            </div>
          ) : primaryAllowAllTarget ? (
            <button
              type="button"
              disabled={submittingId !== null}
              onClick={() => setPendingConfirm(primaryAllowAllTarget)}
              title="Enable Allow All (Bypass) mode for this session after confirmation"
              className="inline-flex items-center gap-1.5 whitespace-nowrap rounded-lg border border-[var(--warn)]/35 bg-[var(--warn-soft)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--warn)] transition hover:brightness-95 disabled:opacity-50"
            >
              <ShieldCheck className="h-3.5 w-3.5 shrink-0" />
              <span>{primaryAllowAllTarget.label}</span>
            </button>
          ) : (
            <span />
          )}

          <div className="flex flex-wrap items-center justify-end gap-1.5">
            {extraAllowAllOptions.map((opt) => (
              <button
                key={opt.option_id}
                type="button"
                disabled={submittingId !== null}
                onClick={() =>
                  setPendingConfirm({
                    mode: 'option',
                    optionId: opt.option_id,
                    label: opt.label || 'Allow All in Session',
                  })
                }
                title={opt.security_warning || '需要二次确认后启用'}
                className="inline-flex items-center gap-1 whitespace-nowrap rounded-lg border border-[var(--warn)]/35 bg-[var(--warn-soft)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--warn)] transition hover:brightness-95 disabled:opacity-50"
              >
                <ShieldCheck className="h-3 w-3 shrink-0" />
                <span>{opt.label}</span>
              </button>
            ))}
            {regularOptions.map((opt) => {
              const isReject = /reject|deny|cancel/i.test(opt.kind || opt.option_id);
              const isPrimary = /allow_once|allow$/i.test(opt.kind || opt.option_id);
              return (
                <button
                  key={opt.option_id}
                  type="button"
                  disabled={submittingId !== null}
                  onClick={() => void handleChoose(opt.option_id)}
                  title={opt.security_warning || undefined}
                  className={`whitespace-nowrap rounded-lg px-3 py-1 text-[12px] font-medium transition disabled:opacity-50 ${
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
