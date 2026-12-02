import { useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeft,
  Bot,
  ChevronRight,
  Code2,
  Columns2,
  FileCode2,
  FileDiff,
  Folder,
  FolderOpen,
  GitBranch,
  GitCommitHorizontal,
  Loader2,
  MessageSquare,
  RefreshCw,
  Rows2,
  Terminal,
  Users,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import { PROJECT_FILTER_NONE, sessionKey, useAppStore } from '../state/useAppStore';
import type { ChatItem, GitDiffFile, ProjectSummary, RightPaneTab, SessionSummary } from '../types/models';
import { buildChatTimelineEntries } from '../state/chatAccumulator';
import { buildSplitDiffRows } from '../utils/diffParser';
import { detectLanguageFromPath, tokenizeCode } from '../utils/syntax';
import { TimelineEntryView } from './TimelineItems';

const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_SESSIONS: SessionSummary[] = [];

export function RightPane() {
  const rightPaneOpen = useAppStore((s) => s.rightPaneOpen);
  const rightPaneWidth = useAppStore((s) => s.rightPaneWidth);
  const rightPaneTab = useAppStore((s) => s.rightPaneTab);
  const rightPaneLoading = useAppStore((s) => s.rightPaneLoading);
  const setRightPaneTab = useAppStore((s) => s.setRightPaneTab);
  const refreshRightPane = useAppStore((s) => s.refreshRightPane);

  if (!rightPaneOpen) return null;

  const tabs: { id: RightPaneTab; label: string; icon: typeof FileDiff }[] = [
    { id: 'diff', label: 'Diff', icon: FileDiff },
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
        <div className="flex items-center gap-1">
          {tabs.map((tab) => {
            const Icon = tab.icon;
            const active = rightPaneTab === tab.id;
            return (
              <button
                key={tab.id}
                type="button"
                onClick={() => setRightPaneTab(tab.id)}
                className={`flex h-7 items-center gap-1.5 rounded-lg px-2.5 text-[12px] font-medium transition ${
                  active
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
                }`}
              >
                <Icon className="h-3.5 w-3.5" strokeWidth={1.75} />
                <span>{tab.label}</span>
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
        {rightPaneTab === 'diff' && <DiffTabView />}
        {rightPaneTab === 'files' && <FilesGitTabView />}
        {rightPaneTab === 'swarm' && <SwarmTabView />}
      </div>
    </aside>
  );
}

function DiffTabView() {
  const diffFiles = useAppStore((s) => s.diffFiles);
  const diffStaged = useAppStore((s) => s.diffStaged);
  const diffViewMode = useAppStore((s) => s.diffViewMode);
  const selectedDiffPath = useAppStore((s) => s.selectedDiffPath);
  const gitStatus = useAppStore((s) => s.gitStatus);

  const setDiffStaged = useAppStore((s) => s.setDiffStaged);
  const setDiffViewMode = useAppStore((s) => s.setDiffViewMode);
  const selectDiffPath = useAppStore((s) => s.selectDiffPath);

  const activeFile = useMemo(
    () => diffFiles.find((f) => f.path === selectedDiffPath) ?? diffFiles[0] ?? null,
    [diffFiles, selectedDiffPath]
  );

  return (
    <div className="flex h-full flex-col">
      {/* Toolbar: Staged/Unstaged + Unified/Split */}
      <div className="flex shrink-0 items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-3 py-2">
        <div className="flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-0.5 text-[11px]">
          <button
            type="button"
            onClick={() => void setDiffStaged(false)}
            className={`rounded-md px-2 py-0.5 font-medium transition ${
              !diffStaged
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)]'
            }`}
          >
            Unstaged
          </button>
          <button
            type="button"
            onClick={() => void setDiffStaged(true)}
            className={`rounded-md px-2 py-0.5 font-medium transition ${
              diffStaged
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)]'
            }`}
          >
            Staged
          </button>
        </div>

        <div className="flex items-center gap-1">
          {gitStatus && (
            <span className="mr-1 font-mono text-[11px]">
              <span className="text-[var(--ok)]">+{gitStatus.total_additions}</span>{' '}
              <span className="text-[var(--danger)]">-{gitStatus.total_deletions}</span>
            </span>
          )}
          <button
            type="button"
            onClick={() => setDiffViewMode('unified')}
            title="Unified diff"
            className={`rounded p-1 ${
              diffViewMode === 'unified'
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]'
            }`}
          >
            <Rows2 className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            onClick={() => setDiffViewMode('split')}
            title="Side-by-side split diff"
            className={`rounded p-1 ${
              diffViewMode === 'split'
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)]'
            }`}
          >
            <Columns2 className="h-3.5 w-3.5" />
          </button>
        </div>
      </div>

      {/* Changed File List */}
      {diffFiles.length === 0 ? (
        <div className="flex flex-1 flex-col items-center justify-center px-6 text-center text-[12.5px] text-[var(--ink-muted)]">
          <FileDiff className="mb-2 h-7 w-7 text-[var(--ink-faint)]" strokeWidth={1.5} />
          <p className="m-0 font-medium text-[var(--ink-secondary)]">Working tree clean</p>
          <p className="mt-1 text-[11.5px] text-[var(--ink-faint)]">
            No {diffStaged ? 'staged' : 'unstaged'} changes in this workspace.
          </p>
        </div>
      ) : (
        <div className="flex min-h-0 flex-1 flex-col">
          <div className="max-h-36 shrink-0 space-y-0.5 overflow-y-auto border-b border-[var(--border-subtle)] p-2">
            {diffFiles.map((f) => {
              const selected = activeFile?.path === f.path;
              return (
                <button
                  key={f.path}
                  type="button"
                  onClick={() => selectDiffPath(f.path)}
                  className={`flex w-full items-center justify-between gap-2 rounded-lg px-2 py-1 text-left text-[12px] transition ${
                    selected
                      ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)] ring-1 ring-[var(--border-subtle)]'
                      : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                  }`}
                >
                  <span className="flex min-w-0 items-center gap-1.5">
                    <span
                      className={`w-3.5 shrink-0 text-center font-mono text-[10.5px] font-bold ${
                        f.status === 'A'
                          ? 'text-[var(--ok)]'
                          : f.status === 'D'
                            ? 'text-[var(--danger)]'
                            : 'text-[var(--warn)]'
                      }`}
                    >
                      {f.status}
                    </span>
                    <span className="truncate font-mono text-[11.5px]">{f.path}</span>
                  </span>
                  <span className="shrink-0 font-mono text-[10.5px]">
                    <span className="text-[var(--ok)]">+{f.additions}</span>{' '}
                    <span className="text-[var(--danger)]">-{f.deletions}</span>
                  </span>
                </button>
              );
            })}
          </div>

          {activeFile && (
            <div className="min-h-0 flex-1 overflow-auto bg-[var(--bg-canvas)]">
              <DiffFileViewer file={activeFile} mode={diffViewMode} />
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function DiffFileViewer({ file, mode }: { file: GitDiffFile; mode: 'unified' | 'split' }) {
  const lang = detectLanguageFromPath(file.path);

  if (mode === 'split') {
    return (
      <div className="font-mono text-[11.5px] leading-[1.5]">
        {file.hunks.map((hunk, hIdx) => {
          const rows = buildSplitDiffRows(hunk);
          return (
            <div key={hIdx}>
              {rows.map((row, rIdx) => {
                if (row.isHeader) {
                  return (
                    <div
                      key={rIdx}
                      className="border-y border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11px] text-[var(--accent-ink)]"
                    >
                      {row.headerText}
                    </div>
                  );
                }
                return (
                  <div key={rIdx} className="grid grid-cols-2 border-b border-[var(--border-subtle)]/40">
                    <div
                      className={`flex min-w-0 border-r border-[var(--border-subtle)] px-1.5 py-0.5 ${
                        row.left?.type === 'delete'
                          ? 'bg-[var(--diff-del-bg)] text-[var(--diff-del-ink)]'
                          : ''
                      }`}
                    >
                      <span className="w-7 shrink-0 select-none text-right pr-1.5 text-[10px] text-[var(--ink-faint)]">
                        {row.left?.oldLineNumber ?? ''}
                      </span>
                      <span className="whitespace-pre-wrap break-all">
                        {row.left ? <SyntaxLine code={row.left.content} language={lang} /> : ''}
                      </span>
                    </div>
                    <div
                      className={`flex min-w-0 px-1.5 py-0.5 ${
                        row.right?.type === 'add'
                          ? 'bg-[var(--diff-add-bg)] text-[var(--diff-add-ink)]'
                          : ''
                      }`}
                    >
                      <span className="w-7 shrink-0 select-none text-right pr-1.5 text-[10px] text-[var(--ink-faint)]">
                        {row.right?.newLineNumber ?? ''}
                      </span>
                      <span className="whitespace-pre-wrap break-all">
                        {row.right ? <SyntaxLine code={row.right.content} language={lang} /> : ''}
                      </span>
                    </div>
                  </div>
                );
              })}
            </div>
          );
        })}
      </div>
    );
  }

  return (
    <div className="font-mono text-[11.5px] leading-[1.5]">
      {file.hunks.map((hunk, hIdx) => (
        <div key={hIdx}>
          {hunk.lines.map((line, lIdx) => {
            if (line.type === 'header') {
              return (
                <div
                  key={lIdx}
                  className="border-y border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11px] text-[var(--accent-ink)]"
                >
                  {line.content}
                </div>
              );
            }
            const bg =
              line.type === 'add'
                ? 'bg-[var(--diff-add-bg)] text-[var(--diff-add-ink)]'
                : line.type === 'delete'
                  ? 'bg-[var(--diff-del-bg)] text-[var(--diff-del-ink)]'
                  : 'text-[var(--ink-secondary)]';
            const prefix = line.type === 'add' ? '+' : line.type === 'delete' ? '-' : ' ';
            return (
              <div key={lIdx} className={`flex min-w-max px-2 py-0.5 ${bg}`}>
                <span className="w-7 shrink-0 select-none text-right pr-1.5 text-[10px] text-[var(--ink-faint)]">
                  {line.oldLineNumber ?? ''}
                </span>
                <span className="w-7 shrink-0 select-none text-right pr-1.5 text-[10px] text-[var(--ink-faint)]">
                  {line.newLineNumber ?? ''}
                </span>
                <span className="w-3 shrink-0 select-none">{prefix}</span>
                <span className="whitespace-pre pr-3">
                  <SyntaxLine code={line.content} language={lang} />
                </span>
              </div>
            );
          })}
        </div>
      ))}
    </div>
  );
}

function FilesGitTabView() {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const selectedProjectFilter = useAppStore((s) => s.selectedProjectFilter);
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const fileTreeByPath = useAppStore((s) => s.fileTreeByPath);
  const currentTreePath = useAppStore((s) => s.currentTreePath);
  const selectedFile = useAppStore((s) => s.selectedFile);
  const selectedFileHighlight = useAppStore((s) => s.selectedFileHighlight);
  const selectedFileFocusNonce = useAppStore((s) => s.selectedFileFocusNonce);
  const gitStatus = useAppStore((s) => s.gitStatus);
  const gitLog = useAppStore((s) => s.gitLog);

  const loadTreePath = useAppStore((s) => s.loadTreePath);
  const openProjectFile = useAppStore((s) => s.openProjectFile);

  const [subTab, setSubTab] = useState<'files' | 'git'>('files');
  const previewContainerRef = useRef<HTMLDivElement>(null);
  const lastFocusNonceRef = useRef(selectedFileFocusNonce);

  useEffect(() => {
    if (selectedFileFocusNonce !== lastFocusNonceRef.current) {
      lastFocusNonceRef.current = selectedFileFocusNonce;
      setSubTab('files');
    }
  }, [selectedFileFocusNonce]);

  const selectedFileLines = useMemo(
    () => (selectedFile && !selectedFile.is_binary ? selectedFile.content.replace(/\r\n/g, '\n').split('\n') : []),
    [selectedFile]
  );

  useEffect(() => {
    if (subTab !== 'files' || !selectedFile || selectedFile.is_binary) return;
    const container = previewContainerRef.current;
    if (!container) return;
    if (selectedFileHighlight) {
      const totalLines = Math.max(1, selectedFileLines.length);
      const targetLine = Math.min(Math.max(1, selectedFileHighlight.startLine), totalLines);
      const lineEl = container.querySelector<HTMLElement>(`[data-line-number="${targetLine}"]`);
      lineEl?.scrollIntoView({ block: 'center', behavior: 'smooth' });
    } else if (selectedFileFocusNonce > 0) {
      container.scrollTop = 0;
    }
  }, [
    subTab,
    selectedFile?.project_id,
    selectedFile?.path,
    selectedFile?.is_binary,
    selectedFileLines.length,
    selectedFileHighlight?.startLine,
    selectedFileHighlight?.endLine,
    selectedFileFocusNonce,
  ]);

  const activeServer = servers.find((s) => s.id === activeServerId);
  const activeSession = sessions.find((s) => s.session_id === activeSessionId) ?? null;
  const activeProject = useMemo(() => {
    if (activeSession?.project_id) {
      return projects.find((p) => p.id === activeSession.project_id) ?? null;
    }
    if (!activeSession) {
      if (draftProjectId === PROJECT_FILTER_NONE) return null;
      const draftMatch = projects.find((p) => p.id === draftProjectId);
      if (draftMatch) return draftMatch;
    }
    return projects.find((p) => p.id === selectedProjectFilter) ?? projects[0] ?? null;
  }, [activeSession, draftProjectId, projects, selectedProjectFilter]);

  const selectedFileProject = useMemo(() => {
    if (!selectedFile?.project_id) return null;
    return projects.find((p) => p.id === selectedFile.project_id) ?? null;
  }, [projects, selectedFile?.project_id]);

  const highlightBadge = useMemo(() => {
    if (!selectedFileHighlight) return null;
    return selectedFileHighlight.startLine === selectedFileHighlight.endLine
      ? `L${selectedFileHighlight.startLine}`
      : `L${selectedFileHighlight.startLine}-L${selectedFileHighlight.endLine}`;
  }, [selectedFileHighlight]);

  const entries = fileTreeByPath[currentTreePath] ?? [];
  const breadcrumbs = currentTreePath ? currentTreePath.split('/').filter(Boolean) : [];

  return (
    <div className="flex h-full flex-col">
      <div className="flex shrink-0 items-center justify-between border-b border-[var(--border-subtle)] px-3 py-2">
        <div className="flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-0.5 text-[11px]">
          <button
            type="button"
            onClick={() => setSubTab('files')}
            className={`rounded-md px-2 py-0.5 font-medium ${
              subTab === 'files'
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)]'
            }`}
          >
            Files
          </button>
          <button
            type="button"
            onClick={() => setSubTab('git')}
            className={`rounded-md px-2 py-0.5 font-medium ${
              subTab === 'git'
                ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                : 'text-[var(--ink-muted)]'
            }`}
          >
            Git Log
          </button>
        </div>

        {activeServer?.isLocal && activeProject && (
          <div className="flex items-center gap-0.5">
            <button
              type="button"
              onClick={() => void tauri.openInExplorer(activeProject.path)}
              title="Open in Explorer"
              className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <FolderOpen className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              onClick={() => void tauri.openInEditor(activeProject.path)}
              title="Open in VS Code"
              className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <Code2 className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              onClick={() => void tauri.openInTerminal(activeProject.path)}
              title="Open External Terminal"
              className="rounded p-1 text-[var(--ink-muted)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <Terminal className="h-3.5 w-3.5" />
            </button>
          </div>
        )}
      </div>

      {subTab === 'files' ? (
        <div className="flex min-h-0 flex-1 flex-col">
          {/* Breadcrumb */}
          <div className="flex shrink-0 flex-wrap items-center gap-1 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[11.5px]">
            <button
              type="button"
              onClick={() => void loadTreePath('')}
              className="font-medium text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
            >
              {activeProject?.name || 'root'}
            </button>
            {breadcrumbs.map((seg, i) => {
              const path = breadcrumbs.slice(0, i + 1).join('/');
              return (
                <span key={path} className="flex items-center gap-1">
                  <ChevronRight className="h-3 w-3 text-[var(--ink-faint)]" />
                  <button
                    type="button"
                    onClick={() => void loadTreePath(path)}
                    className="text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
                  >
                    {seg}
                  </button>
                </span>
              );
            })}
          </div>

          {/* Directory list */}
          <div className="max-h-44 shrink-0 space-y-0.5 overflow-y-auto border-b border-[var(--border-subtle)] p-2">
            {entries.map((entry) => (
              <button
                key={entry.path}
                type="button"
                onClick={() =>
                  entry.is_dir ? void loadTreePath(entry.path) : void openProjectFile(entry.path)
                }
                className={`flex w-full items-center gap-2 rounded-lg px-2 py-1 text-left text-[12px] transition ${
                  selectedFile?.path === entry.path
                    ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)]'
                    : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                }`}
              >
                {entry.is_dir ? (
                  <Folder className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" strokeWidth={1.75} />
                ) : (
                  <FileCode2 className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" strokeWidth={1.75} />
                )}
                <span className="truncate font-mono text-[11.5px]">{entry.name}</span>
              </button>
            ))}
            {entries.length === 0 && (
              <div className="px-2 py-3 text-center text-[11.5px] text-[var(--ink-faint)]">
                Empty directory
              </div>
            )}
          </div>

          {/* Read-only syntax-highlighted file preview */}
          <div
            ref={previewContainerRef}
            data-testid="file-preview-pane"
            className="min-h-0 flex-1 overflow-auto bg-[var(--bg-canvas)]"
          >
            {selectedFile ? (
              <div>
                <div
                  data-testid="file-preview-header"
                  className="sticky top-0 z-10 flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1 text-[11px] font-mono text-[var(--ink-muted)]"
                >
                  <div className="flex min-w-0 items-center gap-1.5">
                    {selectedFileProject && selectedFileProject.id !== activeProject?.id && (
                      <span className="shrink-0 rounded bg-[var(--bg-surface)] px-1.5 py-0.5 text-[10px] font-sans font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)]">
                        {selectedFileProject.name}
                      </span>
                    )}
                    <span className="truncate" title={selectedFile.path}>
                      {selectedFile.path}
                    </span>
                  </div>
                  <div className="flex shrink-0 items-center gap-1.5">
                    {highlightBadge && (
                      <span
                        data-testid="file-preview-line-badge"
                        className="rounded bg-[var(--accent-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--accent-ink)]"
                      >
                        {highlightBadge}
                      </span>
                    )}
                    <span>{selectedFile.language || detectLanguageFromPath(selectedFile.path) || 'text'}</span>
                  </div>
                </div>
                {selectedFile.is_binary ? (
                  <div className="p-4 text-[12px] text-[var(--ink-muted)]">
                    Binary file ({selectedFile.size} bytes) — preview unavailable.
                  </div>
                ) : (
                  <pre className="m-0 py-3 font-mono text-[11.5px] leading-[1.55] text-[var(--ink-primary)]">
                    {selectedFileLines.map((line, i) => {
                      const lineNum = i + 1;
                      const isHighlighted =
                        selectedFileHighlight !== null &&
                        lineNum >= selectedFileHighlight.startLine &&
                        lineNum <= selectedFileHighlight.endLine;
                      return (
                        <div
                          key={i}
                          data-line-number={lineNum}
                          data-highlighted={isHighlighted ? 'true' : undefined}
                          className={`flex border-l-2 pr-3 pl-2.5 ${
                            isHighlighted
                              ? 'border-[var(--accent)] bg-[var(--accent-soft)]'
                              : 'border-transparent'
                          }`}
                        >
                          <span
                            className={`w-8 shrink-0 select-none pr-2 text-right text-[10.5px] ${
                              isHighlighted
                                ? 'font-semibold text-[var(--accent-ink)]'
                                : 'text-[var(--ink-faint)]'
                            }`}
                          >
                            {lineNum}
                          </span>
                          <span className="min-w-0 flex-1 whitespace-pre-wrap break-all">
                            <SyntaxLine
                              code={line}
                              language={selectedFile.language || detectLanguageFromPath(selectedFile.path)}
                            />
                          </span>
                        </div>
                      );
                    })}
                  </pre>
                )}
              </div>
            ) : (
              <div className="flex h-full items-center justify-center p-4 text-[12px] text-[var(--ink-faint)]">
                Select a file above to inspect it read-only.
              </div>
            )}
          </div>
        </div>
      ) : (
        <div className="min-h-0 flex-1 overflow-y-auto p-3 space-y-3">
          {gitStatus && (
            <div className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 text-[12px]">
              <div className="flex items-center justify-between">
                <span className="flex items-center gap-1.5 font-medium text-[var(--ink-primary)]">
                  <GitBranch className="h-3.5 w-3.5 text-[var(--accent)]" />
                  {gitStatus.branch || 'detached'}
                </span>
                <span className="font-mono text-[11px] text-[var(--ink-muted)]">
                  ↑{gitStatus.ahead} ↓{gitStatus.behind}
                </span>
              </div>
              <div className="mt-1.5 flex gap-3 text-[11px] text-[var(--ink-muted)]">
                <span>Staged: {gitStatus.staged.length}</span>
                <span>Unstaged: {gitStatus.unstaged.length}</span>
                <span>Untracked: {gitStatus.untracked.length}</span>
              </div>
            </div>
          )}

          <div className="space-y-1.5">
            <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
              Recent Commits
            </div>
            {gitLog.map((c) => (
              <div
                key={c.hash}
                className="rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-3 py-2"
              >
                <div className="flex items-center justify-between gap-2 text-[11px]">
                  <span className="flex items-center gap-1 font-mono font-medium text-[var(--accent-ink)]">
                    <GitCommitHorizontal className="h-3.5 w-3.5" />
                    {c.short_hash || c.hash.slice(0, 7)}
                  </span>
                  <span className="text-[var(--ink-faint)]">{c.date}</span>
                </div>
                <div className="mt-0.5 text-[12px] font-medium text-[var(--ink-primary)]">
                  {c.message}
                </div>
                <div className="mt-0.5 text-[11px] text-[var(--ink-muted)]">{c.author}</div>
              </div>
            ))}
            {gitLog.length === 0 && (
              <div className="text-[12px] text-[var(--ink-faint)]">No commit history loaded.</div>
            )}
          </div>
        </div>
      )}
    </div>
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

function SyntaxLine({ code, language }: { code: string; language: string }) {
  const tokens = useMemo(() => tokenizeCode(code, language), [code, language]);
  return (
    <>
      {tokens.map((t, i) =>
        t.className ? (
          <span key={i} className={t.className}>
            {t.text}
          </span>
        ) : (
          t.text
        )
      )}
    </>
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

