import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Check,
  ChevronDown,
  FolderOpen,
  FolderPlus,
  GitBranch,
  MessageSquare,
} from 'lucide-react';
import {
  PROJECT_FILTER_NONE,
  useAppStore,
} from '../state/useAppStore';
import type { ProjectSummary, SessionSummary } from '../types/models';

const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_SESSIONS: SessionSummary[] = [];

export function WorkspaceTargetPicker({
  placement = 'up',
}: {
  placement?: 'up' | 'down';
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
      if (e.key === 'Escape') setOpen(false);
    };
    document.addEventListener('mousedown', onMouseDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('mousedown', onMouseDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [open]);

  // Inside an active conversation: crisp read-only workspace badge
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
            ? 'No Project — general / projectless conversation'
            : activeProject?.path || activeSession.cwd || activeSession.project_id
        }
        className="inline-flex h-7 max-w-[200px] items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 text-[11.5px] font-medium text-[var(--ink-secondary)]"
      >
        {isProjectless ? (
          <>
            <MessageSquare className="h-3 w-3 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
            <span className="truncate">No Project</span>
          </>
        ) : (
          <>
            <FolderOpen className="h-3 w-3 shrink-0 text-[var(--accent)]" strokeWidth={1.75} />
            <span className="truncate">
              {activeProject?.name ||
                activeSession.cwd.replace(/[\\/]+$/, '').split(/[\\/]/).pop() ||
                activeSession.project_id}
            </span>
            {activeProject?.git_branch && (
              <span className="hidden items-center gap-0.5 truncate rounded bg-[var(--bg-surface)] px-1 py-0.2 text-[10px] font-normal text-[var(--ink-faint)] sm:inline-flex">
                <GitBranch className="h-2.5 w-2.5 shrink-0" />
                {activeProject.git_branch}
              </span>
            )}
          </>
        )}
      </span>
    );
  }

  // Zero-session draft canvas: interactive Workspace Target Selector pill
  const selectedProject =
    draftProjectId && draftProjectId !== PROJECT_FILTER_NONE
      ? projects.find((p) => p.id === draftProjectId) ?? null
      : null;
  const isNoProject = !selectedProject;

  return (
    <div className="relative" ref={containerRef}>
      <button
        type="button"
        aria-label="Workspace target"
        aria-haspopup="listbox"
        aria-expanded={open}
        onClick={() => setOpen((v) => !v)}
        title={
          isNoProject
            ? 'Start a No Project (general) conversation'
            : `Start in ${selectedProject.name} (${selectedProject.path})`
        }
        className="inline-flex h-7 max-w-[240px] items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 text-[11.5px] font-medium text-[var(--ink-primary)] transition hover:border-[var(--border-strong)] hover:bg-[var(--bg-surface-hover)] focus:outline-none"
      >
        {isNoProject ? (
          <>
            <MessageSquare className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
            <span className="truncate">No Project</span>
          </>
        ) : (
          <>
            <FolderOpen className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" strokeWidth={1.75} />
            <span className="truncate">{selectedProject.name}</span>
            {selectedProject.git_branch && (
              <span className="hidden max-w-[96px] items-center gap-0.5 truncate rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] font-normal text-[var(--ink-muted)] ring-1 ring-[var(--border-subtle)] sm:inline-flex">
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
          aria-label="Select workspace target"
          className={`absolute left-0 z-40 w-[300px] overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)] ${
            placement === 'up' ? 'bottom-full mb-1.5' : 'top-full mt-1.5'
          }`}
        >
          <div className="px-2 py-1 text-[10.5px] font-semibold uppercase tracking-[0.06em] text-[var(--ink-faint)]">
            Workspace Target
          </div>

          {/* First-class No Project option */}
          <button
            type="button"
            role="option"
            aria-selected={isNoProject}
            onClick={() => {
              setDraftProjectId(PROJECT_FILTER_NONE);
              setOpen(false);
            }}
            className={`flex w-full items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left transition ${
              isNoProject
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
            }`}
          >
            <div className="flex min-w-0 items-center gap-2">
              <MessageSquare className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" strokeWidth={1.75} />
              <div className="min-w-0">
                <div className="truncate text-[12.5px] font-medium leading-tight">No Project</div>
                <div className="truncate text-[10.5px] text-[var(--ink-faint)]">
                  General conversation without a bound folder
                </div>
              </div>
            </div>
            {isNoProject && <Check className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />}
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
                      className={`flex w-full items-center justify-between gap-2 rounded-lg px-2.5 py-1.5 text-left transition ${
                        selected
                          ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                      }`}
                    >
                      <div className="flex min-w-0 flex-1 items-start gap-2">
                        <FolderOpen
                          className="mt-0.5 h-3.5 w-3.5 shrink-0 text-[var(--accent)]"
                          strokeWidth={1.75}
                        />
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-1.5">
                            <span className="truncate text-[12.5px] font-medium leading-tight">
                              {proj.name}
                            </span>
                            {proj.git_branch && (
                              <span className="inline-flex shrink-0 items-center gap-0.5 rounded bg-[var(--bg-surface-subtle)] px-1 py-0.5 text-[9.5px] text-[var(--ink-muted)]">
                                <GitBranch className="h-2.5 w-2.5 shrink-0" />
                                {proj.git_branch}
                              </span>
                            )}
                            {proj.dirty_count > 0 && (
                              <span className="shrink-0 rounded bg-[var(--warn-soft)] px-1 text-[9.5px] font-medium text-[var(--warn)]">
                                {proj.dirty_count}
                              </span>
                            )}
                          </div>
                          <div className="mt-0.5 truncate font-mono text-[10px] text-[var(--ink-faint)]">
                            {proj.path}
                          </div>
                        </div>
                      </div>
                      {selected && <Check className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />}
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
                className="flex w-full items-center gap-2 rounded-lg px-2.5 py-2 text-left text-[12px] font-medium text-[var(--accent-ink)] transition hover:bg-[var(--accent-soft)]"
              >
                <FolderPlus className="h-3.5 w-3.5 shrink-0" strokeWidth={1.8} />
                <span>+ Open Local Folder…</span>
              </button>
            </>
          )}
        </div>
      )}
    </div>
  );
}
