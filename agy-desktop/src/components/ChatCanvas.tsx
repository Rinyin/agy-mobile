import { useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowDown,
  ArrowLeft,
  FolderOpen,
  KeyRound,
  Plus,
  RefreshCw,
  Shield,
  Users,
} from 'lucide-react';
import { buildChatTimelineEntries } from '../state/chatAccumulator';
import { sessionKey, useAppStore } from '../state/useAppStore';
import type { ChatItem, SessionSummary } from '../types/models';
import { BrandMark } from './BrandMark';
import { Composer } from './Composer';
import { PermissionBar } from './PermissionBar';
import { TimelineEntryView } from './TimelineItems';

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_CHAT_ITEMS: ChatItem[] = [];

export function ChatCanvas() {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const parentBreadcrumb = useAppStore((s) => s.parentBreadcrumb);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);

  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const items = useAppStore((s) => (key ? s.chatItemsBySession[key] : undefined)) ?? EMPTY_CHAT_ITEMS;

  const returnToParentSession = useAppStore((s) => s.returnToParentSession);
  const launchAgyLoginFlow = useAppStore((s) => s.launchAgyLoginFlow);
  const reloadProxy = useAppStore((s) => s.reloadProxy);
  const respondPermission = useAppStore((s) => s.respondPermission);
  const createSession = useAppStore((s) => s.createSession);
  const setRightPaneTab = useAppStore((s) => s.setRightPaneTab);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? null,
    [servers, activeServerId]
  );
  const activeSession = useMemo(
    () => sessions.find((s) => s.session_id === activeSessionId) ?? null,
    [sessions, activeSessionId]
  );

  const isSessionActive =
    activeSession?.status === 'running' || activeSession?.status === 'waiting_permission';

  const entries = useMemo(
    () => buildChatTimelineEntries(items, isSessionActive),
    [items, isSessionActive]
  );

  const activeSessionPerms = useMemo(
    () =>
      pendingPermissions.filter(
        (p) => p.server_id === activeServerId && p.session_id === activeSessionId
      ),
    [pendingPermissions, activeServerId, activeSessionId]
  );

  const scrollRef = useRef<HTMLDivElement>(null);
  const [autoScroll, setAutoScroll] = useState(true);

  useEffect(() => {
    const el = scrollRef.current;
    if (!el || !autoScroll) return;
    el.scrollTop = el.scrollHeight;
  }, [entries, autoScroll, activeSessionId]);

  const handleScroll = () => {
    const el = scrollRef.current;
    if (!el) return;
    const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight;
    setAutoScroll(distanceFromBottom < 80);
  };

  const scrollToBottom = () => {
    const el = scrollRef.current;
    if (!el) return;
    el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' });
    setAutoScroll(true);
  };

  const needsAuth = activeServer?.info?.auth_status === 'unauthenticated';
  const proxyPendingReload = Boolean(activeServer?.proxyStatus?.reload_pending);

  return (
    <main className="relative flex min-h-0 min-w-0 flex-1 flex-col bg-[var(--bg-canvas)]">
      {/* Subtle Thread Header */}
      {(activeSession || parentBreadcrumb) && (
        <div className="flex h-11 shrink-0 items-center justify-between gap-3 border-b border-[var(--border-subtle)] px-5">
          <div className="flex min-w-0 items-center gap-2">
            {parentBreadcrumb && (
              <button
                type="button"
                onClick={() => void returnToParentSession()}
                className="inline-flex shrink-0 items-center gap-1 rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-0.5 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <ArrowLeft className="h-3 w-3" />
                <span>Return to {parentBreadcrumb.title || 'Parent'}</span>
              </button>
            )}
            <h1 className="m-0 truncate text-[13.5px] font-semibold text-[var(--ink-primary)]">
              {activeSession?.title || `Thread ${(activeSessionId ?? '').slice(0, 8)}`}
            </h1>
            {activeSession?.pool === 'sandbox' && (
              <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--ok-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--ok)]">
                <Shield className="h-3 w-3" />
                Sandbox
              </span>
            )}
          </div>

          <div className="flex shrink-0 items-center gap-2 text-[11.5px] text-[var(--ink-muted)]">
            {activeSession?.has_swarm && (
              <button
                type="button"
                onClick={() => setRightPaneTab('swarm')}
                className="inline-flex items-center gap-1 rounded-full bg-[var(--accent-soft)] px-2.5 py-0.5 text-[11px] font-medium text-[var(--accent-ink)] transition hover:brightness-95"
              >
                <Users className="h-3 w-3" />
                <span>
                  Swarm · {activeSession.swarm_member_count || 1} agents
                </span>
              </button>
            )}
            <span className="hidden max-w-[220px] items-center gap-1 truncate font-mono text-[11px] text-[var(--ink-faint)] lg:inline-flex">
              <FolderOpen className="h-3 w-3 shrink-0" />
              {activeSession?.cwd || 'CLI workspace'}
            </span>
          </div>
        </div>
      )}

      {/* Official Auth Banner (-32000 / unauthenticated) */}
      {needsAuth && (
        <div className="flex items-center justify-between gap-3 border-b border-[var(--warn)]/30 bg-[var(--warn-soft)] px-5 py-2 text-[12.5px]">
          <div className="flex items-center gap-2 text-[var(--ink-primary)]">
            <KeyRound className="h-4 w-4 shrink-0 text-[var(--warn)]" />
            <span>
              <strong>Antigravity sign-in required.</strong> Authenticate using the official{' '}
              <code className="rounded bg-[var(--bg-surface)] px-1 font-mono text-[11.5px]">
                agy acp --login
              </code>{' '}
              command.
            </span>
          </div>
          <button
            type="button"
            onClick={() => void launchAgyLoginFlow()}
            className="shrink-0 rounded-lg bg-[var(--ink-primary)] px-3 py-1 text-[12px] font-medium text-[var(--bg-surface)] transition hover:opacity-90"
          >
            Launch Official agy acp --login
          </button>
        </div>
      )}

      {/* Proxy Reload Pending Banner */}
      {proxyPendingReload && (
        <div className="flex items-center justify-between gap-3 border-b border-[var(--accent)]/25 bg-[var(--accent-soft)] px-5 py-2 text-[12px]">
          <span className="text-[var(--ink-primary)]">
            Windows System Proxy changed — pending reload for active ACP session pool.
          </span>
          <button
            type="button"
            onClick={() => void reloadProxy(true)}
            className="inline-flex shrink-0 items-center gap-1.5 rounded-lg bg-[var(--bg-surface)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            <RefreshCw className="h-3 w-3" />
            Reload Now
          </button>
        </div>
      )}

      {/* Scrollable Reading Column */}
      <div
        ref={scrollRef}
        onScroll={handleScroll}
        className="relative min-h-0 flex-1 overflow-y-auto px-5 py-4"
      >
        {!activeSession ? (
          <div className="mx-auto flex h-full max-w-[460px] flex-col items-center justify-center text-center">
            <div className="mb-4 flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--bg-surface)] shadow-[var(--shadow-composer)] ring-1 ring-[var(--border-subtle)]">
              <BrandMark size={30} />
            </div>
            <h2 className="m-0 text-[18px] font-semibold tracking-tight text-[var(--ink-primary)]">
              Welcome to Antigravity
            </h2>
            <p className="mt-1.5 text-[13px] text-[var(--ink-muted)]">
              Start a thread on This PC or switch to any connected remote machine in the sidebar.
            </p>
            <button
              type="button"
              onClick={() => void createSession({ sandbox: false })}
              className="mt-4 inline-flex items-center gap-1.5 rounded-xl bg-[var(--ink-primary)] px-4 py-2 text-[13px] font-medium text-[var(--bg-surface)] transition hover:opacity-90"
            >
              <Plus className="h-4 w-4" />
              <span>Start New Thread</span>
            </button>
          </div>
        ) : entries.length === 0 ? (
          <div className="mx-auto flex h-full max-w-[520px] flex-col items-center justify-center text-center">
            <BrandMark size={28} className="mb-3 opacity-85" />
            <h2 className="m-0 text-[16px] font-semibold text-[var(--ink-primary)]">
              {activeSession.title || 'New Thread'}
            </h2>
            <p className="mt-1 text-[12.5px] text-[var(--ink-muted)]">
              Use <code className="rounded bg-[var(--bg-surface-hover)] px-1 font-mono">/plan</code>,{' '}
              <code className="rounded bg-[var(--bg-surface-hover)] px-1 font-mono">/swarm</code>, or{' '}
              <code className="rounded bg-[var(--bg-surface-hover)] px-1 font-mono">@file</code> below
              to collaborate with official <code className="font-mono">agy</code>.
            </p>
          </div>
        ) : (
          <div className="mx-auto max-w-[780px] space-y-1 pb-4">
            {entries.map((entry) => (
              <TimelineEntryView
                key={entry.stableKey}
                entry={entry}
                onPreviewAttachment={(att) =>
                  setPreviewAttachment({
                    filename: att.filename,
                    url: att.local_preview_url,
                    mimeType: att.mime_type,
                    size: att.size,
                  })
                }
              />
            ))}
          </div>
        )}
      </div>

      {/* Floating Jump-to-bottom pill */}
      {!autoScroll && activeSession && entries.length > 0 && (
        <div className="pointer-events-none absolute bottom-[152px] left-1/2 z-20 -translate-x-1/2">
          <button
            type="button"
            onClick={scrollToBottom}
            className="pointer-events-auto inline-flex items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] shadow-[var(--shadow-popover)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            <ArrowDown className="h-3.5 w-3.5" />
            <span>Jump to bottom</span>
          </button>
        </div>
      )}

      {/* Sticky Permission Approval Bar + Floating Composer */}
      <div className="shrink-0 px-4">
        <PermissionBar permissions={activeSessionPerms} onRespond={respondPermission} />
      </div>
      <Composer />
    </main>
  );
}
