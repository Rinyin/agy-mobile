import { useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowDown,
  ArrowLeft,
  Clock,
  Folder,
  KeyRound,
  MessageSquare,
  RefreshCw,
  Shield,
  Users,
} from 'lucide-react';
import { buildChatTimelineEntries } from '../state/chatAccumulator';
import { PROJECT_FILTER_NONE, sessionKey, useAppStore } from '../state/useAppStore';
import type { ChatItem, ProjectSummary, SessionSummary } from '../types/models';
import { BranchSwitcher } from './BranchSwitcher';
import { BrandMark } from './BrandMark';
import { Composer } from './Composer';
import { PermissionBar } from './PermissionBar';
import { TimelineEntryView } from './TimelineItems';

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_CHAT_ITEMS: ChatItem[] = [];

export function ChatCanvas() {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftSandbox = useAppStore((s) => s.draftSandbox);
  const parentBreadcrumb = useAppStore((s) => s.parentBreadcrumb);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);

  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const items = useAppStore((s) => (key ? s.chatItemsBySession[key] : undefined)) ?? EMPTY_CHAT_ITEMS;
  const pendingDraftMessage = useAppStore((s) => s.pendingDraftMessage);
  const parkedFromStore = useAppStore((s) => (key ? Boolean(s.parkedBySession[key]) : false));

  const returnToParentSession = useAppStore((s) => s.returnToParentSession);
  const launchAgyLoginFlow = useAppStore((s) => s.launchAgyLoginFlow);
  const reloadProxy = useAppStore((s) => s.reloadProxy);
  const respondPermission = useAppStore((s) => s.respondPermission);
  const allowAllInSession = useAppStore((s) => s.allowAllInSession);
  const setRightPaneTab = useAppStore((s) => s.setRightPaneTab);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);
  const openFileLink = useAppStore((s) => s.openFileLink);
  const rewindSession = useAppStore((s) => s.rewindSession);
  const forkSession = useAppStore((s) => s.forkSession);

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? null,
    [servers, activeServerId]
  );
  const activeSession = useMemo(
    () => sessions.find((s) => s.session_id === activeSessionId) ?? null,
    [sessions, activeSessionId]
  );
  const activeProject = useMemo(() => {
    if (!activeSession?.project_id) return null;
    return projects.find((p) => p.id === activeSession.project_id) ?? null;
  }, [activeSession, projects]);

  const draftProject = useMemo(() => {
    if (!draftProjectId || draftProjectId === PROJECT_FILTER_NONE) return null;
    return projects.find((p) => p.id === draftProjectId) ?? null;
  }, [draftProjectId, projects]);

  const isSessionParked = Boolean(
    activeSession?.parked_waiting_subagents || parkedFromStore
  );
  const isSessionActive =
    !isSessionParked &&
    (activeSession?.status === 'running' || activeSession?.status === 'waiting_permission');

  const displayItems = useMemo<ChatItem[]>(() => {
    if (!activeSession && pendingDraftMessage && pendingDraftMessage.serverId === activeServerId) {
      return [
        {
          kind: 'user_message',
          id: `opt_${pendingDraftMessage.localId}`,
          seq: Number.MAX_SAFE_INTEGER - 1,
          timestamp: pendingDraftMessage.timestamp,
          turnId: '',
          text: pendingDraftMessage.text,
          attachments: pendingDraftMessage.attachments,
        },
      ];
    }
    return items;
  }, [activeSession, pendingDraftMessage, activeServerId, items]);

  const entries = useMemo(
    () => buildChatTimelineEntries(displayItems, isSessionActive, isSessionParked),
    [displayItems, isSessionActive, isSessionParked]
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
      {/* Subtle Thread Header (only shown in active session or breadcrumb; empty draft canvas stays pure Codex airy!) */}
      {(activeSession || parentBreadcrumb) && (
        <div className="flex h-11 shrink-0 items-center justify-between gap-3 border-b border-[var(--border-subtle)]/80 px-5">
          <div className="flex min-w-0 items-center gap-2">
            {parentBreadcrumb && (
              <button
                type="button"
                onClick={() => void returnToParentSession()}
                className="inline-flex shrink-0 items-center gap-1 rounded-full border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-0.5 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <ArrowLeft className="h-3 w-3" />
                <span>Return to {parentBreadcrumb.title || 'Parent'}</span>
              </button>
            )}
            <h1 className="m-0 truncate text-[13.5px] font-medium text-[var(--ink-primary)]">
              {activeSession?.title || `对话 ${(activeSessionId ?? '').slice(0, 8)}`}
            </h1>
            <BranchSwitcher placement="down" />
            {isSessionParked && (
              <span
                data-testid="parked-subagents-badge"
                className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--bg-surface-subtle)] px-2.5 py-0.5 text-[11px] font-medium text-[var(--ink-muted)]"
              >
                <Clock className="h-3 w-3" />
                <span>等待子代理响应</span>
              </span>
            )}
            {activeSession?.pool === 'sandbox' && (
              <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--ok-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--ok)]">
                <Shield className="h-3 w-3" />
                <span>Sandbox</span>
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
                <span>Swarm · {activeSession.swarm_member_count || 1}</span>
              </button>
            )}
            <span
              title={activeProject?.path || activeSession?.cwd || 'No Project'}
              className="hidden max-w-[240px] items-center gap-1 truncate font-mono text-[11px] text-[var(--ink-faint)] lg:inline-flex"
            >
              {activeSession?.project_id ? (
                <>
                  <Folder className="h-3 w-3 shrink-0" />
                  <span className="truncate">{activeProject?.name || activeSession.cwd}</span>
                </>
              ) : (
                <>
                  <MessageSquare className="h-3 w-3 shrink-0" />
                  <span>No Project</span>
                </>
              )}
            </span>
          </div>
        </div>
      )}

      {/* Official Auth Banner (-32000 / unauthenticated) */}
      {needsAuth && (
        <div className="flex items-center justify-between gap-3 border-b border-[var(--warn)]/25 bg-[var(--warn-soft)] px-5 py-2 text-[12.5px]">
          <div className="flex items-center gap-2 text-[var(--ink-primary)]">
            <KeyRound className="h-4 w-4 shrink-0 text-[var(--warn)]" />
            <span>
              <strong>需要登录 Antigravity。</strong>请使用官方{' '}
              <code className="rounded-md bg-[var(--bg-surface)] px-1.5 py-0.5 font-mono text-[11.5px]">
                agy acp --login
              </code>{' '}
              完成认证。
            </span>
          </div>
          <button
            type="button"
            onClick={() => void launchAgyLoginFlow()}
            className="shrink-0 rounded-full bg-[var(--ink-primary)] px-3.5 py-1 text-[12px] font-medium text-[var(--bg-surface)] transition hover:opacity-90"
          >
            启动官方登录
          </button>
        </div>
      )}

      {/* Proxy Reload Pending Banner */}
      {proxyPendingReload && (
        <div className="flex items-center justify-between gap-3 border-b border-[var(--accent)]/20 bg-[var(--accent-soft)] px-5 py-2 text-[12px]">
          <span className="text-[var(--ink-primary)]">
            系统代理已变化，待重载活跃 ACP 会话池。
          </span>
          <button
            type="button"
            onClick={() => void reloadProxy(true)}
            className="inline-flex shrink-0 items-center gap-1.5 rounded-full bg-[var(--bg-surface)] px-3 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            <RefreshCw className="h-3 w-3" />
            <span>立即重载</span>
          </button>
        </div>
      )}

      {/* Scrollable Reading Column */}
      <div
        ref={scrollRef}
        onScroll={handleScroll}
        className="relative min-h-0 flex-1 overflow-y-auto px-6 py-4"
      >
        {!activeSession && entries.length === 0 ? (
          /* Codex-Style Ultra-Calm Empty Draft Canvas */
          <div
            data-testid="draft-canvas"
            className="mx-auto flex h-full max-w-[600px] flex-col items-center justify-center pb-10 text-center"
          >
            <div className="mb-4 flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--bg-surface-subtle)] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)]">
              <BrandMark size={26} />
            </div>

            <h2 className="m-0 text-[22px] font-medium tracking-[-0.02em] text-[var(--ink-primary)]">
              {draftProject ? (
                <>
                  我们应该在{' '}
                  <span
                    title={draftProject.path}
                    className="border-b border-dashed border-[var(--border-strong)] pb-0.5"
                  >
                    {draftProject.name}
                  </span>{' '}
                  中做些什么？
                </>
              ) : (
                '我们今天想做些什么？'
              )}
            </h2>

            {draftSandbox && (
              <div className="mt-3 inline-flex items-center gap-1.5 rounded-full bg-[var(--ok-soft)] px-2.5 py-0.5 text-[11.5px] font-medium text-[var(--ok)]">
                <Shield className="h-3 w-3" />
                <span>Sandbox 隔离模式已开启</span>
              </div>
            )}
          </div>
        ) : entries.length === 0 ? (
          <div className="mx-auto flex h-full max-w-[520px] flex-col items-center justify-center pb-10 text-center">
            <div className="mb-3 flex h-11 w-11 items-center justify-center rounded-2xl bg-[var(--bg-surface-subtle)] ring-1 ring-[var(--border-subtle)]">
              <BrandMark size={24} />
            </div>
            <h2 className="m-0 text-[18px] font-medium text-[var(--ink-primary)]">
              {activeSession?.title || '新对话'}
            </h2>
            <p className="mt-1.5 text-[13px] text-[var(--ink-muted)]">
              输入内容直接开始，或使用 <code className="rounded-md bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 font-mono text-[11.5px]">/btw</code> 随时侧边提问。
            </p>
          </div>
        ) : (
          <div className="mx-auto max-w-[740px] space-y-1.5 pb-4">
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
                onOpenFileLink={openFileLink}
                onRewind={(seq) => void rewindSession(seq)}
                onEditAndResend={(seq, nextText) => void rewindSession(seq, nextText)}
                onFork={(seq) => void forkSession({ upToSeq: seq })}
              />
            ))}
          </div>
        )}
      </div>

      {/* Floating Jump-to-bottom pill */}
      {!autoScroll && activeSession && entries.length > 0 && (
        <div className="pointer-events-none absolute bottom-[164px] left-1/2 z-20 -translate-x-1/2">
          <button
            type="button"
            onClick={scrollToBottom}
            className="pointer-events-auto inline-flex items-center gap-1.5 rounded-full border border-[var(--border-card)] bg-[var(--bg-surface)] px-3 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] shadow-[var(--shadow-popover)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            <ArrowDown className="h-3.5 w-3.5" />
            <span>回到底部</span>
          </button>
        </div>
      )}

      {/* Sticky Permission Approval Bar + 2-Layer Codex Composer */}
      <div className="shrink-0 px-5">
        <PermissionBar
          permissions={activeSessionPerms}
          onRespond={respondPermission}
          onAllowAllInSession={(perm) => allowAllInSession(perm.server_id, perm.session_id)}
        />
      </div>
      <Composer />
    </main>
  );
}
