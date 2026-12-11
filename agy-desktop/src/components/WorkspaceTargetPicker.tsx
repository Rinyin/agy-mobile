import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Check,
  ChevronDown,
  Folder,
  FolderOpen,
  FolderPlus,
  GitBranch,
  MessageSquare,
} from 'lucide-react';
import {
  PROJECT_FILTER_NONE,
  useAppStore,
} from '../state/useAppStore';
import { isImeComposing } from '../lib/ime';
import type { ProjectSummary, SessionSummary } from '../types/models';

const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_SESSIONS: SessionSummary[] = [];

export function WorkspaceTargetPicker({
  placement = 'up',
  variant = 'strip',
}: {
  placement?: 'up' | 'down';
  variant?: 'strip' | 'pill';
}) {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const draftProjectId = useAppStore((s) => s.draftProjectId);

  const setDraftProjectId = useAppStore((s) => s.setDraftProjectId);
  const openLocalFolder = useAppStore((s) => s.openLocalFolder);

  const [open, setOpen] = useState(false);
  const containerRef = useRef<HTMLDivElement>(null);

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? null,
    [servers, activeServerId]
  );
  const activeSession = useMemo(
    () => sessions.find((s) => s.session_id === activeSessionId) ?? null,
    [sessions, activeSessionId]
  );

  useEffect(() => {
    if (!open) return;
    const onMouseDown = (e: MouseEvent) => {
      if (containerRef.current && !containerRef.current.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (isImeComposing(e)) return;
      if (e.key === 'Escape') {
        e.stopPropagation();
        setOpen(false);
      }
    };
    document.addEventListener('mousedown', onMouseDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('mousedown', onMouseDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [open]);

  // Inside an active conversation: clean borderless workspace badge inside Codex docked top strip
  if (activeSession) {
    const activeProject = activeSession.project_id
      ? projects.find((p) => p.id === activeSession.project_id) ?? null
      : null;
    const isProjectless = !activeSession.project_id;

    return (
      <span
        data-testid="active-workspace-badge"
        title={
          isProjectless
            ? '无项目 — 通用对话'
            : activeProject?.path || activeSession.cwd || activeSession.project_id
        }
        className={
          variant === 'strip'
            ? 'inline-flex min-w-0 max-w-[360px] items-center gap-1.5 rounded-lg px-1.5 py-0.5 text-[12px] font-medium text-[var(--ink-secondary)]'
            : 'inline-flex h-7 max-w-[200px] items-center gap-1.5 rounded-full bg-[var(--bg-surface-subtle)] px-2.5 text-[11.5px] font-medium text-[var(--ink-secondary)]'
        }
      >
        {isProjectless ? (
          <>
            <MessageSquare className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.65} />
            <span className="truncate">无项目</span>
          </>
        ) : (
          <>
            <Folder className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.65} />
            <span className="truncate">
              {activeProject?.name ||
                activeSession.cwd.replace(/[\\/]+$/, '').split(/[\\/]/).pop() ||
                activeSession.project_id}
            </span>
            {activeProject?.git_branch && (
              <span className="hidden max-w-[160px] shrink items-center gap-0.5 truncate rounded-md bg-[var(--bg-surface)]/80 px-1.5 py-0.2 text-[10.5px] font-normal text-[var(--ink-faint)] sm:inline-flex">
                <GitBranch className="h-2.5 w-2.5 shrink-0" />
                {activeProject.git_branch}
              </span>
            )}
          </>
        )}
      </span>
    );
  }

  // Zero-session draft canvas: interactive Workspace Target Selector
  const selectedProject =
    draftProjectId && draftProjectId !== PROJECT_FILTER_NONE
      ? projects.find((p) => p.id === draftProjectId) ?? null
      : null;
  const isNoProject = !selectedProject;

  return (
    <div className="relative" ref={containerRef}>
      <button
        type="button"
        aria-label="工作区目标"
        aria-haspopup="listbox"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
        title={
          isNoProject
            ? '开始无项目通用对话'
            : `在 ${selectedProject.name} (${selectedProject.path}) 中开始对话`
        }
        className={
          variant === 'strip'
            ? 'inline-flex min-w-0 max-w-[360px] items-center gap-1.5 rounded-lg px-1.5 py-0.5 text-[12px] font-medium text-[var(--ink-primary)] transition hover:bg-black/[0.04] focus:outline-none dark:hover:bg-white/[0.06]'
            : 'inline-flex h-7 max-w-[240px] items-center gap-1.5 rounded-full bg-[var(--bg-surface-subtle)] px-2.5 text-[12px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)] focus:outline-none'
        }
      >
        {isNoProject ? (
          <>
            <MessageSquare className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.65} />
            <span className="truncate">无项目</span>
          </>
        ) : (
          <>
            <Folder className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.65} />
            <span className="truncate">{selectedProject.name}</span>
            {selectedProject.git_branch && (
              <span className="hidden max-w-[96px] items-center gap-0.5 truncate rounded-md bg-[var(--bg-surface)]/80 px-1.5 py-0.2 text-[10.5px] font-normal text-[var(--ink-faint)] sm:inline-flex">
                <GitBranch className="h-2.5 w-2.5 shrink-0" />
                <span className="truncate">{selectedProject.git_branch}</span>
              </span>
            )}
          </>
        )}
        <ChevronDown className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" />
      </button>

      {open && (
        <div
          role="listbox"
          aria-label="选择工作区目标"
          className={`absolute left-0 z-40 w-[300px] overflow-hidden rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)] ${
            placement === 'up' ? 'bottom-full mb-2' : 'top-full mt-2'
          }`}
        >
          <div className="px-2.5 py-1 text-[11px] font-medium text-[var(--ink-faint)]">
            选择工作区文件夹
          </div>

          <button
            type="button"
            role="option"
            aria-selected={isNoProject}
            onClick={() => {
              setDraftProjectId(PROJECT_FILTER_NONE);
              setOpen(false);
            }}
            className={`flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition ${
              isNoProject
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
            }`}
          >
            <div className="flex min-w-0 items-center gap-2">
              <MessageSquare className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.7} />
              <div className="min-w-0">
                <div className="truncate text-[12.5px] font-medium leading-tight">无项目</div>
                <div className="truncate text-[10.5px] text-[var(--ink-faint)]">
                  不绑定项目目录的通用对话
                </div>
              </div>
            </div>
            {isNoProject && <Check className="h-3.5 w-3.5 shrink-0 text-[var(--ink-primary)]" />}
          </button>

          {projects.length > 0 && (
            <>
              <div className="my-1.5 border-t border-[var(--border-subtle)]" />
              <div className="max-h-52 space-y-0.5 overflow-y-auto">
                {projects.map((proj) => {
                  const selected = selectedProject?.id === proj.id;
                  return (
                    <button
                      key={proj.id}
                      type="button"
                      role="option"
                      aria-selected={selected}
                      onClick={() => {
                        setDraftProjectId(proj.id);
                        setOpen(false);
                      }}
                      className={`flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-1.5 text-left transition ${
                        selected
                          ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                      }`}
                    >
                      <div className="flex min-w-0 flex-1 items-start gap-2">
                        <FolderOpen
                          className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]"
                          strokeWidth={1.7}
                        />
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5">
                            <span className="truncate text-[12.5px] font-medium leading-tight">
                              {proj.name}
                            </span>
                            {proj.git_branch && (
                              <span className="inline-flex shrink-0 items-center gap-0.5 rounded-md bg-[var(--bg-surface-subtle)] px-1 py-0.5 text-[9.5px] text-[var(--ink-muted)]">
                                <GitBranch className="h-2.5 w-2.5 shrink-0" />
                                {proj.git_branch}
                              </span>
                            )}
                          </div>
                          <div className="mt-0.5 truncate font-mono text-[10px] text-[var(--ink-faint)]">
                            {proj.path}
                          </div>
                        </div>
                      </div>
                      {selected && <Check className="h-3.5 w-3.5 shrink-0 text-[var(--ink-primary)]" />}
                    </button>
                  );
                })}
              </div>
            </>
          )}

          {activeServer?.isLocal && (
            <>
              <div className="my-1.5 border-t border-[var(--border-subtle)]" />
              <button
                type="button"
                onClick={() => {
                  setOpen(false);
                  void openLocalFolder();
                }}
                className="flex w-full items-center gap-2 rounded-xl px-2.5 py-2 text-left text-[12px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
              >
                <FolderPlus className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
                <span>+ 打开本地文件夹…</span>
              </button>
            </>
          )}
        </div>
      )}
    </div>
  );
}
