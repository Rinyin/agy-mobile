import { useEffect, useMemo, useRef, useState } from 'react';
import { Check, ChevronDown, GitBranch, Plus } from 'lucide-react';
import { computeLocalBranches, sessionKey, useAppStore } from '../state/useAppStore';
import type { SessionSummary } from '../types/models';

const EMPTY_SESSIONS: SessionSummary[] = [];

export function BranchSwitcher({ placement = 'down' }: { placement?: 'up' | 'down' }) {
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const storedBranches = useAppStore((s) => (key ? s.branchesBySession[key] : undefined));
  const selectSession = useAppStore((s) => s.selectSession);
  const forkSession = useAppStore((s) => s.forkSession);

  const [open, setOpen] = useState(false);
  const containerRef = useRef<HTMLDivElement>(null);

  const activeSession = useMemo(
    () => sessions.find((s) => s.session_id === activeSessionId) ?? null,
    [sessions, activeSessionId]
  );

  const branches = useMemo(() => {
    if (!activeSessionId) return [];
    if (storedBranches && storedBranches.length > 0) return storedBranches;
    return computeLocalBranches(sessions, activeSessionId);
  }, [storedBranches, sessions, activeSessionId]);

  useEffect(() => {
    if (!open) return;
    const onDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false);
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);

  if (!activeSession || (branches.length <= 1 && !activeSession.parent_session_id)) {
    return null;
  }

  return (
    <div className="relative" ref={containerRef}>
      <button
        type="button"
        data-testid="branch-switcher-trigger"
        aria-label="Switch conversation branch"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
        className="inline-flex items-center gap-1 rounded-full bg-[var(--bg-surface)] px-2.5 py-0.5 text-[11.5px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
      >
        <GitBranch className="h-3 w-3 text-[var(--accent)]" strokeWidth={1.8} />
        <span>分支 ({Math.max(branches.length, 1)})</span>
        <ChevronDown className="h-3 w-3 opacity-60" />
      </button>

      {open && (
        <div
          data-testid="branch-switcher-popover"
          className={`absolute left-0 z-50 w-[280px] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)] ${
            placement === 'up' ? 'bottom-full mb-2' : 'top-full mt-2'
          }`}
        >
          <div className="flex items-center justify-between px-2.5 py-1">
            <span className="text-[11px] font-medium text-[var(--ink-faint)]">对话分支树</span>
            <span className="text-[10.5px] text-[var(--ink-faint)]">{branches.length} 个分支</span>
          </div>

          <div className="max-h-56 space-y-0.5 overflow-y-auto">
            {branches.map((br) => {
              const isCurrent = br.session_id === activeSessionId;
              const isRoot = !br.parent_session_id;
              return (
                <button
                  key={br.session_id}
                  type="button"
                  onClick={() => {
                    setOpen(false);
                    if (!isCurrent) {
                      void selectSession(activeServerId, br.session_id);
                    }
                  }}
                  className={`flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition ${
                    isCurrent
                      ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                      : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                  }`}
                >
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-1.5">
                      <GitBranch className="h-3 w-3 shrink-0 text-[var(--ink-muted)]" />
                      <span className="truncate text-[12.5px] font-medium">
                        {br.branch_label || (isRoot ? '主线' : br.title || br.session_id.slice(0, 8))}
                      </span>
                      {br.branch_from_seq ? (
                        <span className="shrink-0 rounded bg-[var(--bg-surface-subtle)] px-1 font-mono text-[9.5px] text-[var(--ink-faint)]">
                          #{br.branch_from_seq}
                        </span>
                      ) : null}
                    </div>
                    <div className="mt-0.5 truncate text-[11px] text-[var(--ink-faint)]">
                      {br.title || br.session_id}
                    </div>
                  </div>
                  {isCurrent && <Check className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />}
                </button>
              );
            })}
          </div>

          <div className="my-1.5 border-t border-[var(--border-subtle)]" />

          <button
            type="button"
            onClick={() => {
              setOpen(false);
              void forkSession();
            }}
            className="flex w-full items-center gap-1.5 rounded-xl px-2.5 py-1.5 text-[12px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <Plus className="h-3.5 w-3.5" />
            <span>从当前位置新建分支</span>
          </button>
        </div>
      )}
    </div>
  );
}
