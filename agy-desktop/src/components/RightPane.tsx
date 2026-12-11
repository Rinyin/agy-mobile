import { Suspense, lazy, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeft,
  Bot,
  Check,
  ChevronRight,
  Copy,
  FileDiff,
  FolderOpen,
  Loader2,
  MessageSquare,
  RefreshCw,
  Users,
} from 'lucide-react';
import { sessionKey, useAppStore } from '../state/useAppStore';
import type { AgentActivity, ChatItem, RightPaneTab } from '../types/models';
import { buildChatTimelineEntries } from '../state/chatAccumulator';
import { DiffInspector } from './DiffInspector';
import { FilesGitInspector } from './FilesGitInspector';
import { TimelineEntryView } from './TimelineItems';

const WorktreeModal = lazy(() =>
  import('./modals/WorktreeModal').then((m) => ({ default: m.WorktreeModal }))
);

type SwarmStatusFilter = 'all' | 'active' | 'issue';

const ACTIVE_WORKER_STATES = new Set([
  'working',
  'running',
  'pending',
  'starting',
  'queued',
  'waiting_permission',
  'in_progress',
]);

const ISSUE_WORKER_STATES = new Set([
  'error',
  'failed',
  'blocked',
  'crashed',
  'killed',
  'timeout',
  'timed_out',
  'cancelled',
  'canceled',
]);

const ERROR_DOT_STATES = new Set(['error', 'failed', 'blocked', 'crashed', 'timeout', 'timed_out']);

function isActiveWorkerState(state: string): boolean {
  return ACTIVE_WORKER_STATES.has((state || '').trim().toLowerCase());
}

function isIssueWorkerState(state: string): boolean {
  return ISSUE_WORKER_STATES.has((state || '').trim().toLowerCase());
}

function workerDotClass(state: string): string {
  const norm = (state || '').trim().toLowerCase();
  if (ACTIVE_WORKER_STATES.has(norm)) return 'agy-pulse bg-[var(--accent)]';
  if (ERROR_DOT_STATES.has(norm)) return 'bg-[var(--danger)]';
  if (norm === 'killed' || norm === 'stopped' || norm === 'cancelled' || norm === 'canceled') {
    return 'bg-[var(--ink-faint)]';
  }
  return 'bg-[var(--ok)]';
}

function formatWorkerStateLabel(state: string): string {
  const norm = (state || '').trim().toLowerCase();
  switch (norm) {
    case 'working':
    case 'running':
    case 'in_progress':
      return '运行中';
    case 'waiting':
      return '等待中';
    case 'idle':
      return '空闲';
    case 'pending':
    case 'starting':
      return '启动中';
    case 'queued':
      return '排队中';
    case 'waiting_permission':
      return '等待审批';
    case 'completed':
    case 'done':
    case 'finished':
      return '已完成';
    case 'killed':
      return '已终止';
    case 'stopped':
      return '已停止';
    case 'cancelled':
    case 'canceled':
      return '已取消';
    case 'error':
    case 'failed':
      return '失败';
    case 'blocked':
      return '已阻塞';
    case 'crashed':
      return '异常退出';
    case 'timeout':
    case 'timed_out':
      return '已超时';
    default:
      return state;
  }
}

function countActiveSwarmWorkers(activity: AgentActivity): number {
  const seenIds = new Set<string>();
  let count = 0;
  for (const member of activity.swarm?.members ?? []) {
    if (!isActiveWorkerState(member.state)) continue;
    const cid = (member.conversation_id || '').trim();
    if (cid) seenIds.add(cid);
    count += 1;
  }
  for (const sub of activity.subagents) {
    if (!isActiveWorkerState(sub.status)) continue;
    const sid = (sub.id || '').trim();
    if (sid && seenIds.has(sid)) continue;
    count += 1;
  }
  return count;
}

export function RightPane() {
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const rightPaneWidth = useAppStore((s) => s.rightPaneWidth);
  const rightPaneTab = useAppStore((s) => s.rightPaneTab);
  const rightPaneLoading = useAppStore((s) => s.rightPaneLoading);
  const gitStatus = useAppStore((s) => s.gitStatus);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const activeSessionKey = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const activeActivity = useAppStore((s) =>
    activeSessionKey ? s.activityBySession[activeSessionKey] : undefined
  );
  const activeSessionSummary = useAppStore((s) =>
    activeSessionId
      ? (s.sessionsByServer[activeServerId] ?? []).find((x) => x.session_id === activeSessionId)
      : undefined
  );
  const setRightPaneTab = useAppStore((s) => s.setRightPaneTab);
  const refreshRightPane = useAppStore((s) => s.refreshRightPane);

  const [worktreeProjectId, setWorktreeProjectId] = useState<string | null>(null);

  if (!rightPaneOpen) return null;

  const dirtyCount = gitStatus
    ? new Set([
        ...gitStatus.staged.map((f) => f.path),
        ...gitStatus.unstaged.map((f) => f.path),
        ...gitStatus.untracked.map((f) => f.path),
      ]).size
    : 0;
  const activeSwarmCount = activeActivity
    ? countActiveSwarmWorkers(activeActivity)
    : (activeSessionSummary?.swarm_working_count ?? 0) +
      (activeSessionSummary?.running_subagent_count ?? 0);

  const tabs: {
    id: RightPaneTab;
    label: string;
    icon: typeof FileDiff;
    badge?: number;
    badgeTestId?: string;
    title?: string;
  }[] = [
    { id: 'diff', label: 'Diff', icon: FileDiff, badge: dirtyCount > 0 ? dirtyCount : undefined },
    { id: 'files', label: '文件与 Git', icon: FolderOpen },
    {
      id: 'swarm',
      label: 'Swarm',
      icon: Users,
      badge: activeSwarmCount > 0 ? activeSwarmCount : undefined,
      badgeTestId: 'swarm-active-badge',
      title: activeSwarmCount > 0 ? `Swarm（${activeSwarmCount} 个运行中）` : undefined,
    },
  ];

  return (
    <aside
      style={{ width: rightPaneWidth }}
      className="flex h-full shrink-0 flex-col overflow-hidden rounded-2xl bg-[var(--bg-canvas)] shadow-[var(--shadow-shell-sheet)]"
    >
      {/* Tab Header */}
      <div className="flex h-11 shrink-0 items-center justify-between gap-1 border-b border-[var(--border-subtle)] px-2.5">
        <div className="flex min-w-0 flex-1 items-center gap-1 overflow-x-auto">
          {tabs.map((tab) => {
            const Icon = tab.icon;
            const active = rightPaneTab === tab.id;
            return (
              <button
                key={tab.id}
                type="button"
                title={tab.title}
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
                    data-testid={tab.badgeTestId}
                    className="whitespace-nowrap rounded-full bg-[var(--accent-soft)] px-1.5 text-[9.5px] font-semibold tabular-nums text-[var(--accent-ink)]"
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
          onClick={() => void refreshRightPane({ refreshFiles: true })}
          title="刷新检查器"
          aria-label="刷新检查器"
          className="flex h-7 w-7 shrink-0 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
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
  const [statusFilter, setStatusFilter] = useState<SwarmStatusFilter>('all');

  useEffect(() => {
    setStatusFilter('all');
  }, [key]);

  // Subagent transcripts open INSIDE this panel; the main canvas stays on the parent thread.
  const openWorker = (childId: string, title: string, role?: string) => {
    if (!activeSessionId || !childId) return;
    void openChildInspector(activeServerId, activeSessionId, childId, { title, role });
  };

  const allMembers = activity?.swarm?.members ?? [];
  const allSubagents = activity?.subagents ?? [];
  const matchesFilter = (state: string) =>
    statusFilter === 'all'
      ? true
      : statusFilter === 'active'
        ? isActiveWorkerState(state)
        : isIssueWorkerState(state);
  const totalWorkerCount = allMembers.length + allSubagents.length;
  const activeWorkerCount =
    allMembers.filter((m) => isActiveWorkerState(m.state)).length +
    allSubagents.filter((sub) => isActiveWorkerState(sub.status)).length;
  const issueWorkerCount =
    allMembers.filter((m) => isIssueWorkerState(m.state)).length +
    allSubagents.filter((sub) => isIssueWorkerState(sub.status)).length;
  const filteredMembers = allMembers.filter((m) => matchesFilter(m.state));
  const filteredSubagents = allSubagents.filter((sub) => matchesFilter(sub.status));
  const filterEmpty =
    statusFilter !== 'all' && filteredMembers.length === 0 && filteredSubagents.length === 0;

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
        <p className="m-0 font-medium text-[var(--ink-secondary)]">暂无活跃的 Swarm 或子代理</p>
        <p className="mt-1 text-[11.5px] text-[var(--ink-faint)]">
          在当前对话中调用 <code className="font-mono">/swarm</code> 或子代理后，可在此实时查看成员列表与消息板。
        </p>
      </div>
    );
  }

  const filterOptions: { id: SwarmStatusFilter; label: string; count: number; showCount: boolean }[] = [
    { id: 'all', label: '全部', count: totalWorkerCount, showCount: totalWorkerCount > 0 },
    { id: 'active', label: '运行中', count: activeWorkerCount, showCount: activeWorkerCount > 0 },
    { id: 'issue', label: '异常', count: issueWorkerCount, showCount: issueWorkerCount > 0 },
  ];

  return (
    <div className="h-full space-y-4 overflow-y-auto p-3">
      {totalWorkerCount > 0 && (
        <div
          role="group"
          aria-label="筛选 Swarm 状态"
          data-testid="swarm-status-filters"
          className="flex flex-wrap items-center gap-1"
        >
          {filterOptions.map((opt) => {
            const selected = statusFilter === opt.id;
            return (
              <button
                key={opt.id}
                type="button"
                aria-pressed={selected}
                onClick={() => setStatusFilter(opt.id)}
                className={`inline-flex h-6 shrink-0 items-center gap-1 whitespace-nowrap rounded-full px-2.5 text-[11px] font-medium transition ${
                  selected
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-strong)]'
                    : 'bg-[var(--bg-surface-subtle)] text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                }`}
              >
                <span>{opt.label}</span>
                {opt.showCount && (
                  <span className="text-[10px] tabular-nums opacity-75">{opt.count}</span>
                )}
              </button>
            );
          })}
        </div>
      )}

      {/* Swarm Header & Roster */}
      {activity.swarm && (
        <section className="space-y-2.5">
          <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-3">
            <div className="flex items-center justify-between gap-2">
              <span className="min-w-0 truncate text-[12.5px] font-semibold text-[var(--ink-primary)]">
                {activity.swarm.title || '当前 Swarm'}
              </span>
              <span
                className={`shrink-0 whitespace-nowrap rounded-full px-2 py-0.5 text-[10px] font-semibold ${
                  activity.swarm.active
                    ? 'bg-[var(--ok-soft)] text-[var(--ok)]'
                    : 'bg-[var(--bg-surface-subtle)] text-[var(--ink-muted)]'
                }`}
              >
                {activity.swarm.active ? '进行中' : '已归档'}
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

          {(statusFilter === 'all' || filteredMembers.length > 0) && (
          <div className="space-y-1.5">
            <div className="text-[10.5px] font-semibold tracking-wider text-[var(--ink-faint)]">
              成员列表（
              {statusFilter === 'all'
                ? allMembers.length
                : `${filteredMembers.length}/${allMembers.length}`}
              ）
            </div>
            {filteredMembers.map((m) => {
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
                      <span className={`h-2 w-2 shrink-0 rounded-full ${workerDotClass(m.state)}`} />
                      <span className="truncate font-mono text-[12px] font-semibold text-[var(--ink-primary)]">
                        @{m.name}
                      </span>
                      <span className="shrink-0 whitespace-nowrap rounded bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 text-[10px] text-[var(--ink-muted)]">
                        {formatWorkerStateLabel(m.state)}
                      </span>
                    </div>
                    {isCurrent ? (
                      <span className="inline-flex shrink-0 items-center rounded-md bg-[var(--accent-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-ink)]">
                        当前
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
                        无会话 ID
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
          )}

          {activity.swarm.messages.length > 0 && (
            <div className="space-y-1.5">
              <div className="flex items-center gap-1 text-[10.5px] font-semibold tracking-wider text-[var(--ink-faint)]">
                <MessageSquare className="h-3 w-3" />
                消息板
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

      {filterEmpty && (
        <div
          data-testid="swarm-filter-empty"
          className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/50 px-4 py-6 text-center text-[12px] text-[var(--ink-muted)]"
        >
          <p className="m-0">
            当前没有「{statusFilter === 'active' ? '运行中' : '异常'}」成员或子代理。
          </p>
          <button
            type="button"
            onClick={() => setStatusFilter('all')}
            className="mt-2 inline-flex shrink-0 items-center whitespace-nowrap rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-2.5 py-1 text-[11px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            显示全部
          </button>
        </div>
      )}

      {/* Subagents */}
      {allSubagents.length > 0 && (statusFilter === 'all' || filteredSubagents.length > 0) && (
        <section className="space-y-1.5">
          <div className="flex items-center gap-1 text-[10.5px] font-semibold tracking-wider text-[var(--ink-faint)]">
            <Bot className="h-3 w-3" />
            子代理（
            {statusFilter === 'all'
              ? allSubagents.length
              : `${filteredSubagents.length}/${allSubagents.length}`}
            ）
          </div>
          {filteredSubagents.map((sub) => {
            const sid = (sub.id || '').trim();
            const isCurrent = Boolean(sid && sid === activeSessionId);
            const canOpen = Boolean(sid && !isCurrent);
            const handleOpenSub = () => {
              if (!canOpen) return;
              openWorker(sid, sub.role || sub.type_name || '子代理', sub.role);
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
                    <span className={`h-2 w-2 shrink-0 rounded-full ${workerDotClass(sub.status)}`} />
                    <span className="truncate text-[12px] font-semibold text-[var(--ink-primary)]">
                      {sub.role || sub.type_name || '子代理'}
                    </span>
                  </div>
                  {isCurrent ? (
                    <span className="inline-flex shrink-0 items-center rounded-md bg-[var(--accent-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-ink)]">
                      当前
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
                      无会话 ID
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
  const latestReplyText = useMemo(() => {
    for (let i = items.length - 1; i >= 0; i -= 1) {
      const item = items[i];
      if (item.kind === 'agent_message' && item.text.trim()) {
        return item.text.trim();
      }
    }
    return '';
  }, [items]);

  const [copiedReply, setCopiedReply] = useState(false);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const clearCopyTimer = () => {
    if (copyTimerRef.current !== null) {
      clearTimeout(copyTimerRef.current);
      copyTimerRef.current = null;
    }
  };
  useEffect(() => clearCopyTimer, []);
  useEffect(() => {
    clearCopyTimer();
    setCopiedReply(false);
  }, [inspector?.sessionId]);

  const handleCopyLatestReply = async () => {
    if (!latestReplyText || typeof navigator === 'undefined' || !navigator.clipboard?.writeText) {
      return;
    }
    try {
      await navigator.clipboard.writeText(latestReplyText);
      clearCopyTimer();
      setCopiedReply(true);
      copyTimerRef.current = setTimeout(() => {
        copyTimerRef.current = null;
        setCopiedReply(false);
      }, 1500);
    } catch {
      // Clipboard write unavailable in restricted context
    }
  };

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
          aria-label="返回 Swarm 列表"
          title="返回 Swarm 列表"
          className="flex h-7 w-7 items-center justify-center rounded-md text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <ArrowLeft className="h-3.5 w-3.5" />
        </button>
        <span
          className={`h-2 w-2 shrink-0 rounded-full ${
            isRunning ? 'agy-pulse bg-[var(--accent)]' : workerDotClass(memberState)
          }`}
        />
        <div className="min-w-0 flex-1">
          <div className="truncate font-mono text-[12.5px] font-semibold text-[var(--ink-primary)]">{inspector.title}</div>
          {(inspector.role || memberState) && (
            <div className="truncate text-[10.5px] text-[var(--ink-faint)]">
              {[inspector.role, memberState ? formatWorkerStateLabel(memberState) : ''].filter(Boolean).join(' · ')}
            </div>
          )}
        </div>
        <button
          type="button"
          disabled={!latestReplyText}
          onClick={() => void handleCopyLatestReply()}
          aria-label="复制最新回复"
          title={latestReplyText ? (copiedReply ? '已复制最新回复' : '复制最新回复') : '暂无可复制的回复'}
          className="inline-flex h-7 shrink-0 items-center gap-1 whitespace-nowrap rounded-md border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 text-[11px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:cursor-not-allowed disabled:opacity-40"
        >
          {copiedReply ? (
            <>
              <Check className="h-3 w-3 shrink-0 text-[var(--ok)]" />
              <span>已复制</span>
            </>
          ) : (
            <>
              <Copy className="h-3 w-3 shrink-0" />
              <span>复制回复</span>
            </>
          )}
        </button>
        <button
          type="button"
          onClick={() => void refreshChildInspector()}
          aria-label="重新加载子代理对话"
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

