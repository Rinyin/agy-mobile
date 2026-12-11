import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Activity,
  ChevronDown,
  Command,
  Copy,
  Flame,
  Minus,
  Monitor,
  PanelLeft,
  PanelRight,
  Server,
  ShieldAlert,
  Square,
  SquarePen,
  TerminalSquare,
  X,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import { isImeComposing } from '../lib/ime';
import { collectChildSessionIds } from '../state/childSessions';
import { useAppStore } from '../state/useAppStore';
import { GitBranchSwitcher } from './BranchSwitcher';
import { APP_NAME, BrandMark } from './BrandMark';

export function Titlebar() {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const sessionsByServer = useAppStore((s) => s.sessionsByServer);
  const parkedBySession = useAppStore((s) => s.parkedBySession);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);
  const activityBySession = useAppStore((s) => s.activityBySession);
  const childSessionRegistry = useAppStore((s) => s.childSessionRegistry);
  const sidebarCollapsed = useAppStore((s) => s.sidebarCollapsed);
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const terminalOpen = useAppStore((s) => s.terminalOpen);
  const missionControlOpen = useAppStore((s) => s.missionControlOpen);

  const setSidebarCollapsed = useAppStore((s) => s.setSidebarCollapsed);
  const setRightPaneOpen = useAppStore((s) => s.setRightPaneOpen);
  const setTerminalOpen = useAppStore((s) => s.setTerminalOpen);
  const setActiveModal = useAppStore((s) => s.setActiveModal);
  const setMissionControlOpen = useAppStore((s) => s.setMissionControlOpen);
  const startNewDraft = useAppStore((s) => s.startNewDraft);
  const selectSession = useAppStore((s) => s.selectSession);

  const [maximized, setMaximized] = useState(false);
  const popoverRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    void tauri.isWindowMaximized().then(setMaximized).catch(() => {});
  }, []);

  useEffect(() => {
    if (!missionControlOpen) return;
    const onDocClick = (e: MouseEvent) => {
      if (popoverRef.current && !popoverRef.current.contains(e.target as Node)) {
        setMissionControlOpen(false);
      }
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (isImeComposing(e)) return;
      if (e.key === 'Escape') {
        e.stopPropagation();
        setMissionControlOpen(false);
      }
    };
    document.addEventListener('mousedown', onDocClick);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('mousedown', onDocClick);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [missionControlOpen, setMissionControlOpen]);

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? servers[0] ?? null,
    [servers, activeServerId]
  );

  const warmPool = activeServer?.info?.warm_pool;

  const warmPoolSummary = useMemo(() => {
    if (!warmPool?.enabled) return null;
    const paused = Boolean(warmPool.paused_reason?.trim());
    const warming = warmPool.warming_count > 0;
    const ready = warmPool.ready_count;
    const dotClass = paused
      ? 'bg-[var(--warn)]'
      : warming
        ? 'agy-pulse bg-[var(--accent)]'
        : ready > 0
          ? 'bg-[var(--ok)]'
          : 'bg-[var(--ink-faint)]';
    const parts = [
      `预热池：就绪 ${ready}`,
      warming ? `预热中 ${warmPool.warming_count}` : null,
      `命中 ${warmPool.hits} / 未命中 ${warmPool.misses}`,
      paused ? `已暂停（${warmPool.paused_reason}）` : null,
    ].filter(Boolean);
    return {
      ready,
      warming,
      paused,
      dotClass,
      tooltip: parts.join(' · '),
    };
  }, [warmPool]);

  const aggregate = useMemo(() => {
    let runningCount = 0;
    const activeItems: {
      serverId: string;
      serverName: string;
      sessionId: string;
      title: string;
      status: string;
    }[] = [];

    for (const srv of servers) {
      const list = sessionsByServer[srv.id] ?? [];
      const childIds = collectChildSessionIds(srv.id, list, activityBySession, childSessionRegistry);
      for (const sess of list) {
        if (childIds.has(sess.session_id)) continue;
        const key = `${srv.id}::${sess.session_id}`;
        const isParked = Boolean(sess.parked_waiting_subagents || parkedBySession[key]);
        if (!isParked && (sess.status === 'running' || sess.status === 'waiting_permission')) {
          runningCount += 1;
          activeItems.push({
            serverId: srv.id,
            serverName: srv.isLocal ? '此电脑（本地）' : srv.name,
            sessionId: sess.session_id,
            title: sess.title || `对话 ${sess.session_id.slice(0, 8)}`,
            status: sess.status,
          });
        }
      }
    }
    return { runningCount, activeItems };
  }, [servers, sessionsByServer, parkedBySession, activityBySession, childSessionRegistry]);

  const showLiveActivityPill =
    aggregate.runningCount > 0 || pendingPermissions.length > 0 || missionControlOpen;

  return (
    <header
      data-tauri-drag-region
      className="relative z-30 flex h-[38px] shrink-0 select-none items-center justify-between bg-[var(--bg-shell)] px-2.5"
    >
      {/* Left: Sidebar toggle + quiet brand mark + active Git branch switcher */}
      <div className="flex min-w-0 items-center gap-2" data-tauri-drag-region>
        <button
          type="button"
          data-no-drag
          onClick={() => setSidebarCollapsed(!sidebarCollapsed)}
          title={sidebarCollapsed ? '展开侧边栏 (Ctrl+B)' : '收起侧边栏 (Ctrl+B)'}
          aria-label="切换侧边栏"
          className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <PanelLeft className="h-[15px] w-[15px]" strokeWidth={1.65} />
        </button>

        {sidebarCollapsed && (
          <button
            type="button"
            data-no-drag
            onClick={() => startNewDraft()}
            title="新建对话 (Ctrl+N)"
            aria-label="新建对话"
            className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            <SquarePen className="h-[15px] w-[15px]" strokeWidth={1.65} />
          </button>
        )}

        <div className="flex shrink-0 items-center gap-1.5 pl-0.5" data-tauri-drag-region>
          <BrandMark size={16} />
          <span className="text-[12.5px] font-semibold tracking-[-0.01em] text-[var(--ink-secondary)]">
            {APP_NAME}
          </span>
        </div>

        <GitBranchSwitcher />
      </div>

      {/* Center: Quiet search trigger + live activity pill ONLY when genuinely running/pending approval */}
      <div className="flex items-center gap-2" data-no-drag>
        {showLiveActivityPill && (
          <div className="relative" ref={popoverRef}>
            <button
              type="button"
              data-testid="live-activity-pill"
              onClick={() => setMissionControlOpen(!missionControlOpen)}
              aria-label="全局任务总览"
              className={`flex h-7 items-center gap-1.5 rounded-full px-2.5 text-[11.5px] font-medium transition ${
                pendingPermissions.length > 0
                  ? 'bg-[var(--warn-soft)] text-[var(--warn)]'
                  : aggregate.runningCount > 0
                    ? 'bg-[var(--accent-soft)] text-[var(--accent-ink)]'
                    : 'bg-[var(--bg-surface-hover)] text-[var(--ink-secondary)]'
              }`}
            >
              <span
                className={`h-1.5 w-1.5 rounded-full ${
                  pendingPermissions.length > 0
                    ? 'agy-pulse bg-[var(--warn)]'
                    : aggregate.runningCount > 0
                      ? 'agy-pulse bg-[var(--accent)]'
                      : 'bg-[var(--ok)]'
                }`}
              />
              <span>
                {aggregate.runningCount > 0 ? `${aggregate.runningCount} 运行中` : '全部空闲'}
              </span>
              {pendingPermissions.length > 0 && (
                <>
                  <span className="opacity-40">·</span>
                  <span className="flex items-center gap-1 font-semibold">
                    <ShieldAlert className="h-3 w-3" strokeWidth={1.9} />
                    {pendingPermissions.length} 待审批
                  </span>
                </>
              )}
              <ChevronDown className="h-3 w-3 opacity-60" />
            </button>

            {missionControlOpen && (
              <div
                role="dialog"
                aria-label="全局任务总览"
                className="absolute left-1/2 top-9 z-50 w-[360px] -translate-x-1/2 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-3 shadow-[var(--shadow-popover)]"
              >
                <div className="mb-2 flex items-center justify-between px-1">
                  <span className="text-[11.5px] font-medium text-[var(--ink-muted)]">
                    任务总览 · 全部设备
                  </span>
                  <span className="text-[11px] text-[var(--ink-faint)]">
                    {servers.length} 台设备
                  </span>
                </div>

                {pendingPermissions.length > 0 && (
                  <div className="mb-2.5">
                    <div className="mb-1 flex items-center gap-1.5 px-1 text-[11px] font-medium text-[var(--warn)]">
                      <ShieldAlert className="h-3.5 w-3.5" />
                      待审批 ({pendingPermissions.length})
                    </div>
                    <div className="space-y-1">
                      {pendingPermissions.map((perm) => {
                        const srv = servers.find((s) => s.id === perm.server_id);
                        return (
                          <button
                            key={perm.req_id}
                            type="button"
                            onClick={() => {
                              setMissionControlOpen(false);
                              void selectSession(perm.server_id, perm.session_id);
                            }}
                            className="flex w-full items-start justify-between gap-2 rounded-xl bg-[var(--warn-soft)] px-2.5 py-2 text-left transition hover:brightness-95"
                          >
                            <div className="min-w-0">
                              <div className="truncate text-[12px] font-medium text-[var(--ink-primary)]">
                                {perm.title}
                              </div>
                              <div className="truncate font-mono text-[11px] text-[var(--ink-muted)]">
                                {perm.command_or_path || perm.summary}
                              </div>
                            </div>
                            <span className="shrink-0 rounded-md bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--ink-secondary)]">
                              {srv?.isLocal ? '此电脑（本地）' : srv?.name || perm.server_id}
                            </span>
                          </button>
                        );
                      })}
                    </div>
                  </div>
                )}

                <div>
                  <div className="mb-1 flex items-center gap-1.5 px-1 text-[11px] font-medium text-[var(--ink-muted)]">
                    <Activity className="h-3.5 w-3.5" />
                    运行中的对话 ({aggregate.activeItems.length})
                  </div>
                  {aggregate.activeItems.length === 0 ? (
                    <div className="rounded-xl bg-[var(--bg-surface-subtle)] px-3 py-3 text-center text-[12px] text-[var(--ink-muted)]">
                      当前没有运行中的任务
                    </div>
                  ) : (
                    <div className="max-h-52 space-y-1 overflow-y-auto">
                      {aggregate.activeItems.map((it) => (
                        <button
                          key={`${it.serverId}::${it.sessionId}`}
                          type="button"
                          onClick={() => {
                            setMissionControlOpen(false);
                            void selectSession(it.serverId, it.sessionId);
                          }}
                          className="flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-1.5 text-left transition hover:bg-[var(--bg-surface-hover)]"
                        >
                          <div className="flex min-w-0 items-center gap-2">
                            <span
                              className={`h-2 w-2 shrink-0 rounded-full ${
                                it.status === 'waiting_permission'
                                  ? 'bg-[var(--warn)]'
                                  : 'agy-pulse bg-[var(--accent)]'
                              }`}
                            />
                            <span className="truncate text-[12.5px] text-[var(--ink-primary)]">
                              {it.title}
                            </span>
                          </div>
                          <span className="flex shrink-0 items-center gap-1 rounded-md bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 text-[10.5px] text-[var(--ink-muted)]">
                            {it.serverId === 'local' ? (
                              <Monitor className="h-3 w-3" />
                            ) : (
                              <Server className="h-3 w-3" />
                            )}
                            {it.serverName}
                          </span>
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              </div>
            )}
          </div>
        )}

        <button
          type="button"
          onClick={() => setActiveModal('command-palette')}
          className="flex h-7 items-center gap-1.5 rounded-full bg-[var(--bg-surface)]/80 px-3 text-[12px] text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)] transition hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)]"
          title="打开命令面板 (Ctrl+K)"
        >
          <Command className="h-3 w-3 opacity-75" strokeWidth={1.75} />
          <span className="hidden sm:inline">搜索或跳转…</span>
          <kbd className="rounded-md bg-[var(--bg-surface-subtle)] px-1.5 py-0.2 text-[10px] font-medium text-[var(--ink-faint)]">
            Ctrl K
          </kbd>
        </button>
      </div>

      {/* Right: Warm-pool indicator, panel toggles & crisp window controls */}
      <div className="flex items-center gap-0.5" data-no-drag>
        {warmPoolSummary && (
          <button
            type="button"
            data-testid="warm-pool-pill"
            onClick={() => setActiveModal('settings')}
            title={warmPoolSummary.tooltip}
            aria-label={warmPoolSummary.tooltip}
            className="mr-1 hidden h-6 items-center gap-1.5 rounded-full border border-[var(--border-subtle)] bg-[var(--bg-surface)]/75 px-2 text-[10.5px] font-medium text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface)] hover:text-[var(--ink-primary)] md:inline-flex"
          >
            <span className={`h-1.5 w-1.5 shrink-0 rounded-full ${warmPoolSummary.dotClass}`} />
            <Flame className="h-3 w-3 text-[var(--ink-faint)]" strokeWidth={1.75} />
            <span className="font-mono tabular-nums">{warmPoolSummary.ready}</span>
          </button>
        )}

        <button
          type="button"
          onClick={() => setTerminalOpen(!terminalOpen)}
          title="切换终端 (Ctrl+`)"
          aria-label="切换终端"
          className={`flex h-7 w-7 items-center justify-center rounded-lg transition ${
            terminalOpen
              ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
              : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
          }`}
        >
          <TerminalSquare className="h-[15px] w-[15px]" strokeWidth={1.65} />
        </button>

        <button
          type="button"
          onClick={() => setRightPaneOpen(!rightPaneOpen)}
          title="切换右侧检查器 (Diff / 文件与 Git / Swarm)"
          aria-label="切换右侧检查器"
          className={`flex h-7 w-7 items-center justify-center rounded-lg transition ${
            rightPaneOpen
              ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
              : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
          }`}
        >
          <PanelRight className="h-[15px] w-[15px]" strokeWidth={1.65} />
        </button>

        <div className="mx-1 h-3.5 w-[1px] bg-[var(--border-subtle)]" />

        <button
          type="button"
          onClick={() => void tauri.minimizeWindow()}
          aria-label="最小化窗口"
          className="flex h-7 w-8 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <Minus className="h-3.5 w-3.5" strokeWidth={1.7} />
        </button>
        <button
          type="button"
          onClick={async () => setMaximized(await tauri.toggleMaximizeWindow())}
          aria-label={maximized ? '还原窗口' : '最大化窗口'}
          className="flex h-7 w-8 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          {maximized ? (
            <Copy className="h-3 w-3" strokeWidth={1.7} />
          ) : (
            <Square className="h-3 w-3" strokeWidth={1.7} />
          )}
        </button>
        <button
          type="button"
          onClick={() => void tauri.closeWindow()}
          aria-label="关闭窗口"
          className="flex h-7 w-8 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--danger)] hover:text-white"
        >
          <X className="h-3.5 w-3.5" strokeWidth={1.7} />
        </button>
      </div>
    </header>
  );
}
