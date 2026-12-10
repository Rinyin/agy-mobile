import { Suspense, lazy, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeft,
  Bot,
  ChevronRight,
  FileDiff,
  FolderOpen,
  Loader2,
  MessageSquare,
  RefreshCw,
  Users,
} from 'lucide-react';
import { sessionKey, useAppStore } from '../state/useAppStore';
import type { ChatItem, RightPaneTab } from '../types/models';
import { buildChatTimelineEntries } from '../state/chatAccumulator';
import { DiffInspector } from './DiffInspector';
import { FilesGitInspector } from './FilesGitInspector';
import { TimelineEntryView } from './TimelineItems';

const WorktreeModal = lazy(() =>
  import('./modals/WorktreeModal').then((m) => ({ default: m.WorktreeModal }))
);

export function RightPane() {
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const rightPaneWidth = useAppStore((s) => s.rightPaneWidth);
  const rightPaneTab = useAppStore((s) => s.rightPaneTab);
  const rightPaneLoading = useAppStore((s) => s.rightPaneLoading);
  const gitStatus = useAppStore((s) => s.gitStatus);
  const setRightPaneTab = useAppStore((s) => s.setRightPaneTab);
  const refreshRightPane = useAppStore((s) => s.refreshRightPane);

  const [worktreeProjectId, setWorktreeProjectId] = useState<string | null>(null);

  if (!rightPaneOpen) return null;

  const dirtyCount = gitStatus
    ? gitStatus.staged.length + gitStatus.unstaged.length + gitStatus.untracked.length
    : 0;

  const tabs: { id: RightPaneTab; label: string; icon: typeof FileDiff; badge?: number }[] = [
    { id: 'diff', label: 'Diff', icon: FileDiff, badge: dirtyCount > 0 ? dirtyCount : undefined },
    { id: 'files', label: 'Files & Git', icon: FolderOpen },
    { id: 'swarm', label: 'Swarm', icon: Users },
  ];

  return (
    <aside
      style={{ width: rightPaneWidth }}
      className="flex h-full shrink-0 flex-col overflow-hidden rounded-2xl bg-[var(--bg-canvas)] shadow-[var(--shadow-shell-sheet)]"
    >
      {/* Tab Header */}
      <div className="flex h-11 shrink-0 items-center justify-between border-b border-[var(--border-subtle)] px-2.5">
        <div className="flex min-w-0 items-center gap-1">
          {tabs.map((tab) => {
            const Icon = tab.icon;
            const active = rightPaneTab === tab.id;
            return (
              <button
                key={tab.id}
                type="button"
                onClick={() => setRightPaneTab(tab.id)}
                className={`flex h-7 shrink-0 items-center gap-1.5 whitespace-nowrap rounded-lg px-2.5 text-[12px] font-medium transition ${
                  active
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                }`}
              >
                <Icon className="h-3.5 w-3.5" strokeWidth={1.75} />
                <span>{tab.label}</span>
                {tab.badge !== undefined && (
                  <span
                    aria-hidden="true"
                    className="rounded-full bg-[var(--accent-soft)] px-1.5 text-[9.5px] font-semibold tabular-nums text-[var(--accent-ink)]"
                  >
                    {tab.badge}
                  </span>
                )}
              </button>
            );
          })}
        </div>

        <button
          type="button"
          onClick={() => void refreshRightPane()}
          title="Refresh Inspector"
          aria-label="Refresh inspector"
          className="flex h-7 w-7 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${rightPaneLoading ? 'animate-spin' : ''}`} />
        </button>
      </div>

      {/* Tab Body */}
      <div className="min-h-0 flex-1 overflow-hidden">
        {rightPaneTab === 'diff' && <DiffInspector />}
        {rightPaneTab === 'files' && (
          <FilesGitInspector onOpenWorktrees={(pid) => setWorktreeProjectId(pid)} />
        )}
        {rightPaneTab === 'swarm' && <SwarmTabView />}
      </div>

      {worktreeProjectId !== null && (
        <Suspense fallback={null}>
          <WorktreeModal
            open
            projectId={worktreeProjectId}
            onClose={() => setWorktreeProjectId(null)}
          />
        </Suspense>
      )}
    </aside>
  );
}

function SwarmTabView() {
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const activity = useAppStore((s) => (key ? s.activityBySession[key] : undefined)) ?? null;
  const openChildInspector = useAppStore((s) => s.openChildInspector);
  const childInspector = useAppStore((s) => s.childInspector);

  // Subagent transcripts open INSIDE this panel; the main canvas stays on the parent thread.
  const openWorker = (childId: string, title: string, role?: string) => {
    if (!activeSessionId || !childId) return;
    void openChildInspector(activeServerId, activeSessionId, childId, { title, role });
  };

  if (
    childInspector &&
    activeSessionId &&
    childInspector.serverId === activeServerId &&
    childInspector.parentSessionId === activeSessionId
  ) {
    return <ChildTranscriptPanel />;
  }

  if (!activity || (activity.subagents.length === 0 && !activity.swarm)) {
    return (
      <div className="flex h-full flex-col items-center justify-center px-6 text-center text-[12.5px] text-[var(--ink-muted)]">
        <Users className="mb-2 h-7 w-7 text-[var(--ink-faint)]" strokeWidth={1.5} />
        <p className="m-0 font-medium text-[var(--ink-secondary)]">No active Swarm or Subagents</p>
        <p className="mt-1 text-[11.5px] text-[var(--ink-faint)]">
          Invoke <code className="font-mono">/swarm</code> or subagents in this thread to monitor
          their roster and message board live.
        </p>
      </div>
    );
  }

  return (
    <div className="h-full space-y-4 overflow-y-auto p-3">
      {/* Swarm Header & Roster */}
      {activity.swarm && (
        <section className="space-y-2.5">
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-3">
            <div className="flex items-center justify-between gap-2">
              <span className="text-[12.5px] font-semibold text-[var(--ink-primary)]">
                {activity.swarm.title || 'Active Swarm'}
              </span>
              <span
                className={`rounded-full px-2 py-0.5 text-[10px] font-semibold ${
                  activity.swarm.active
                    ? 'bg-[var(--ok-soft)] text-[var(--ok)]'
                    : 'bg-[var(--bg-surface-subtle)] text-[var(--ink-muted)]'
                }`}
              >
                {activity.swarm.active ? 'Live' : 'Settled'}
              </span>
            </div>
            {activity.swarm.goal_title && (
              <p className="mt-1 mb-0 text-[12px] font-medium text-[var(--ink-secondary)]">
                {activity.swarm.goal_title}
              </p>
            )}
            {activity.swarm.goal_line && (
              <p className="mt-0.5 mb-0 text-[11.5px] text-[var(--ink-muted)]">
                {activity.swarm.goal_line}
              </p>
            )}
          </div>

          <div className="space-y-1.5">
            <div className="text-[10.5px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
              Roster ({activity.swarm.members.length})
            </div>
            {activity.swarm.members.map((m) => {
              const cid = (m.conversation_id || '').trim();
              const isCurrent = Boolean(cid && cid === activeSessionId);
              const canOpen = Boolean(cid && !isCurrent);
              const handleOpenMember = () => {
                if (!canOpen) return;
                openWorker(cid, `@${m.name}`, m.role);
              };
              return (
                <div
                  key={m.name}
                  data-testid={`swarm-member-${m.name}`}
                  role={canOpen ? 'button' : undefined}
                  tabIndex={canOpen ? 0 : undefined}
                  onClick={canOpen ? handleOpenMember : undefined}
                  onKeyDown={
                    canOpen
                      ? (e) => {
                          if (e.key === 'Enter' || e.key === ' ') {
                            e.preventDefault();
                            handleOpenMember();
                          }
                        }
                      : undefined
                  }
                  className={`rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 transition ${
                    canOpen
                      ? 'cursor-pointer hover:border-[var(--border-strong)] hover:bg-[var(--bg-surface-subtle)]/70'
                      : ''
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <div className="flex min-w-0 items-center gap-1.5">
                      <span
                        className={`h-2 w-2 shrink-0 rounded-full ${
                          m.state === 'working'
                            ? 'agy-pulse bg-[var(--accent)]'
                            : m.state === 'killed' || m.state === 'stopped'
                              ? 'bg-[var(--ink-faint)]'
                              : 'bg-[var(--ok)]'
                        }`}
                      />
                      <span className="truncate font-mono text-[12px] font-semibold text-[var(--ink-primary)]">
                        @{m.name}
                      </span>
                      <span className="rounded bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--ink-muted)]">
                        {m.state}
                      </span>
                    </div>
                    {isCurrent ? (
                      <span className="inline-flex shrink-0 items-center rounded-md bg-[var(--accent-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-ink)]">
                        Current
                      </span>
                    ) : cid ? (
                      <button
                        type="button"
                        onClick={(e) => {
                          e.stopPropagation();
                          handleOpenMember();
                        }}
                        className="inline-flex shrink-0 items-center gap-1 rounded-md bg-[var(--bg-surface-subtle)] px-2 py-0.5 text-[11px] font-medium text-[var(--accent-ink)] transition hover:bg-[var(--accent-soft)]"
                      >
                        <span>查看</span>
                        <ChevronRight className="h-3 w-3" />
                      </button>
                    ) : (
                      <span className="shrink-0 text-[10.5px] text-[var(--ink-faint)]">
                        No session ID
                      </span>
                    )}
                  </div>
                  {m.task && (
                    <p className="mt-1 mb-0 text-[11.5px] text-[var(--ink-secondary)]">{m.task}</p>
                  )}
                  <div className="mt-1 flex items-center justify-between text-[10.5px] text-[var(--ink-faint)]">
                    <span>{m.model}</span>
                    {m.last_post_time && <span>#{m.last_post_seq} · {m.last_post_time}</span>}
                  </div>
                </div>
              );
            })}
          </div>

          {activity.swarm.messages.length > 0 && (
            <div className="space-y-1.5">
              <div className="flex items-center gap-1 text-[10.5px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
                <MessageSquare className="h-3 w-3" />
                Message Board
              </div>
              {activity.swarm.messages.map((msg) => (
                <div
                  key={msg.seq}
                  className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2.5 py-2 text-[11.5px]"
                >
                  <div className="flex items-center justify-between text-[10.5px]">
                    <span className="font-mono font-semibold text-[var(--accent-ink)]">
                      #{msg.seq} @{msg.agent}
                    </span>
                    <span className="text-[var(--ink-faint)]">{msg.time}</span>
                  </div>
                  <p className="mt-1 mb-0 text-[var(--ink-secondary)]">{msg.text}</p>
                </div>
              ))}
            </div>
          )}
        </section>
      )}

      {/* Subagents */}
      {activity.subagents.length > 0 && (
        <section className="space-y-1.5">
          <div className="flex items-center gap-1 text-[10.5px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
            <Bot className="h-3 w-3" />
            Subagents ({activity.subagents.length})
          </div>
          {activity.subagents.map((sub) => {
            const sid = (sub.id || '').trim();
            const isCurrent = Boolean(sid && sid === activeSessionId);
            const canOpen = Boolean(sid && !isCurrent);
            const handleOpenSub = () => {
              if (!canOpen) return;
              openWorker(sid, sub.role || sub.type_name || 'Subagent', sub.role);
            };
            return (
              <div
                key={sub.id || sub.tool_call_id}
                data-testid={`subagent-card-${sub.id || sub.tool_call_id}`}
                role={canOpen ? 'button' : undefined}
                tabIndex={canOpen ? 0 : undefined}
                onClick={canOpen ? handleOpenSub : undefined}
                onKeyDown={
                  canOpen
                    ? (e) => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          handleOpenSub();
                        }
                      }
                    : undefined
                }
                className={`rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 transition ${
                  canOpen
                    ? 'cursor-pointer hover:border-[var(--border-strong)] hover:bg-[var(--bg-surface-subtle)]/70'
                    : ''
                }`}
              >
                <div className="flex items-center justify-between gap-2">
                  <div className="flex min-w-0 items-center gap-1.5">
                    <span
                      className={`h-2 w-2 shrink-0 rounded-full ${
                        sub.status === 'running' ? 'agy-pulse bg-[var(--accent)]' : 'bg-[var(--ok)]'
                      }`}
                    />
                    <span className="truncate text-[12px] font-semibold text-[var(--ink-primary)]">
                      {sub.role || sub.type_name || 'Subagent'}
                    </span>
                  </div>
                  {isCurrent ? (
                    <span className="inline-flex shrink-0 items-center rounded-md bg-[var(--accent-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-ink)]">
                      Current
                    </span>
                  ) : sid ? (
                    <button
                      type="button"
                      onClick={(e) => {
                        e.stopPropagation();
                        handleOpenSub();
                      }}
                      className="inline-flex shrink-0 items-center gap-1 rounded-md bg-[var(--bg-surface-subtle)] px-2 py-0.5 text-[11px] font-medium text-[var(--accent-ink)] hover:bg-[var(--accent-soft)]"
                    >
                      <span>查看</span>
                      <ChevronRight className="h-3 w-3" />
                    </button>
                  ) : (
                    <span className="shrink-0 text-[10.5px] text-[var(--ink-faint)]">
                      No session ID
                    </span>
                  )}
                </div>
                {sub.last_update && (
                  <p className="mt-1 mb-0 text-[11.5px] text-[var(--ink-secondary)]">
                    {sub.last_update}
                  </p>
                )}
                <div className="mt-1 text-[10.5px] text-[var(--ink-faint)]">{sub.model}</div>
              </div>
            );
          })}
        </section>
      )}
    </div>
  );
}

const EMPTY_CHILD_ITEMS: ChatItem[] = [];

/**
 * Read-only subagent / Swarm-worker transcript rendered inside the right panel.
 * Live events keep flowing into the same per-session accumulator, so this view
 * updates in place while the parent thread stays in the main canvas.
 */
function ChildTranscriptPanel() {
  const inspector = useAppStore((s) => s.childInspector);
  const closeChildInspector = useAppStore((s) => s.closeChildInspector);
  const refreshChildInspector = useAppStore((s) => s.refreshChildInspector);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);
  const openFileLink = useAppStore((s) => s.openFileLink);
  const key = inspector ? sessionKey(inspector.serverId, inspector.sessionId) : '';
  const items = useAppStore((s) => (key ? s.chatItemsBySession[key] : undefined)) ?? EMPTY_CHILD_ITEMS;
  const childSummary = useAppStore((s) =>
    inspector ? (s.sessionsByServer[inspector.serverId] ?? []).find((x) => x.session_id === inspector.sessionId) : undefined
  );
  const parentActivity = useAppStore((s) =>
    inspector ? s.activityBySession[sessionKey(inspector.serverId, inspector.parentSessionId)] : undefined
  );

  const memberState = useMemo(() => {
    if (!inspector) return '';
    const m = parentActivity?.swarm?.members.find((x) => (x.conversation_id || '').trim() === inspector.sessionId);
    if (m) return m.state;
    const sub = parentActivity?.subagents.find((x) => (x.id || '').trim() === inspector.sessionId);
    return sub?.status ?? '';
  }, [inspector, parentActivity]);

  const isRunning =
    childSummary?.status === 'running' ||
    childSummary?.status === 'waiting_permission' ||
    memberState === 'working' ||
    memberState === 'running';

  const entries = useMemo(() => buildChatTimelineEntries(items, isRunning, false), [items, isRunning]);

  const scrollRef = useRef<HTMLDivElement>(null);
  const [stickToBottom, setStickToBottom] = useState(true);
  useEffect(() => {
    const el = scrollRef.current;
    if (el && stickToBottom) el.scrollTop = el.scrollHeight;
  }, [entries, stickToBottom]);

  if (!inspector) return null;

  return (
    <div data-testid="child-transcript-panel" className="flex h-full flex-col">
      <div className="flex h-10 shrink-0 items-center gap-1.5 border-b border-[var(--border-subtle)] px-2">
        <button
          type="button"
          onClick={closeChildInspector}
          aria-label="Back to Swarm roster"
          title="返回 Swarm 列表"
          className="flex h-7 w-7 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <ArrowLeft className="h-3.5 w-3.5" />
        </button>
        <span
          className={`h-2 w-2 shrink-0 rounded-full ${
            isRunning ? 'agy-pulse bg-[var(--accent)]' : memberState === 'killed' || memberState === 'stopped' ? 'bg-[var(--ink-faint)]' : 'bg-[var(--ok)]'
          }`}
        />
        <div className="min-w-0 flex-1">
          <div className="truncate font-mono text-[12.5px] font-semibold text-[var(--ink-primary)]">{inspector.title}</div>
          {(inspector.role || memberState) && (
            <div className="truncate text-[10.5px] text-[var(--ink-faint)]">
              {[inspector.role, memberState].filter(Boolean).join(' · ')}
            </div>
          )}
        </div>
        <button
          type="button"
          onClick={() => void refreshChildInspector()}
          aria-label="Reload subagent transcript"
          title="重新加载"
          className="flex h-7 w-7 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${inspector.loading ? 'animate-spin' : ''}`} />
        </button>
      </div>

      <div
        ref={scrollRef}
        onScroll={() => {
          const el = scrollRef.current;
          if (!el) return;
          setStickToBottom(el.scrollHeight - el.scrollTop - el.clientHeight < 60);
        }}
        className="min-h-0 flex-1 overflow-y-auto px-3 py-3 [&_.agy-prose]:text-[13px]"
      >
        {inspector.error ? (
          <div className="rounded-xl border border-[var(--danger)]/30 bg-[var(--danger-soft)] px-3 py-2.5 text-[12px] text-[var(--danger)]">
            <div className="font-medium">无法加载子代理对话</div>
            <div className="mt-0.5 break-words opacity-90">{inspector.error}</div>
            <button
              type="button"
              onClick={() => void refreshChildInspector()}
              className="mt-2 rounded-md bg-[var(--bg-surface)] px-2 py-0.5 text-[11.5px] font-medium text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)] hover:bg-[var(--bg-surface-hover)]"
            >
              重试
            </button>
          </div>
        ) : inspector.loading && entries.length === 0 ? (
          <div className="flex h-full items-center justify-center gap-2 text-[12px] text-[var(--ink-muted)]">
            <Loader2 className="h-3.5 w-3.5 animate-spin" />
            <span>正在加载子代理对话…</span>
          </div>
        ) : entries.length === 0 ? (
          <div className="flex h-full items-center justify-center text-[12px] text-[var(--ink-faint)]">
            子代理还没有输出
          </div>
        ) : (
          <div className="space-y-1.5">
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
              />
            ))}
          </div>
        )}
      </div>
      <div className="shrink-0 border-t border-[var(--border-subtle)] px-3 py-1.5 text-[10.5px] text-[var(--ink-faint)]">
        只读预览 · 主对话保持在父会话
      </div>
    </div>
  );
}

