import {
  useEffect,
  useMemo,
  useRef,
  useState,
  type ClipboardEvent,
  type DragEvent,
  type KeyboardEvent,
} from 'react';
import {
  ArrowUp,
  AtSign,
  FileText,
  FolderPlus,
  Image as ImageIcon,
  Loader2,
  Paperclip,
  Plus,
  Shield,
  Slash,
  Sparkles,
  Square,
  X,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import { PROJECT_FILTER_NONE, sessionKey, useAppStore } from '../state/useAppStore';
import type {
  ContextUsage,
  ProjectSummary,
  PromptMode,
  QueuedPromptItem,
  SessionConfigOptions,
  SessionSummary,
  SlashCommandItem,
} from '../types/models';
import { EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS, formatBytes, formatTokenCount } from '../utils/format';
import {
  detectMentionTrigger,
  detectSlashTrigger,
  filterMentionPaths,
  filterSlashCommands,
} from '../utils/mentionFilter';
import { WorkspaceTargetPicker } from './WorkspaceTargetPicker';

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_COMMANDS: SlashCommandItem[] = [];
const EMPTY_QUEUED: QueuedPromptItem[] = [];

export function Composer() {
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftSandbox = useAppStore((s) => s.draftSandbox);
  const draftAdditionalDirs = useAppStore((s) => s.draftAdditionalDirs);
  const composerFocusNonce = useAppStore((s) => s.composerFocusNonce);
  const stagedAttachments = useAppStore((s) => s.stagedAttachments);
  const isSendingPrompt = useAppStore((s) => s.isSendingPrompt);
  const workspaceFileIndex = useAppStore((s) => s.workspaceFileIndex);

  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const config = useAppStore((s) => (key ? s.configBySession[key] : undefined)) ?? null;
  const liveCommands = useAppStore((s) => (key ? s.commandsBySession[key] : undefined)) ?? EMPTY_COMMANDS;
  const contextUsage = useAppStore((s) => (key ? s.contextUsageBySession[key] : undefined)) ?? null;
  const queuedPrompts = useAppStore((s) => (key ? s.queuedPromptsBySession[key] : undefined)) ?? EMPTY_QUEUED;

  const setDraftSandbox = useAppStore((s) => s.setDraftSandbox);
  const addDraftAdditionalDir = useAppStore((s) => s.addDraftAdditionalDir);
  const removeDraftAdditionalDir = useAppStore((s) => s.removeDraftAdditionalDir);
  const stageFiles = useAppStore((s) => s.stageFiles);
  const removeStagedAttachment = useAppStore((s) => s.removeStagedAttachment);
  const sendPrompt = useAppStore((s) => s.sendPrompt);
  const cancelActiveTurn = useAppStore((s) => s.cancelActiveTurn);
  const cancelQueuedPrompt = useAppStore((s) => s.cancelQueuedPrompt);
  const patchActiveSessionConfig = useAppStore((s) => s.patchActiveSessionConfig);
  const ensureWorkspaceFileIndex = useAppStore((s) => s.ensureWorkspaceFileIndex);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);

  const activeServer = useMemo(
    () => servers.find((s) => s.id === activeServerId) ?? null,
    [servers, activeServerId]
  );
  const activeSession = useMemo(
    () => sessions.find((s) => s.session_id === activeSessionId) ?? null,
    [sessions, activeSessionId]
  );
  const draftProject = useMemo(() => {
    if (!draftProjectId || draftProjectId === PROJECT_FILTER_NONE) return null;
    return projects.find((p) => p.id === draftProjectId) ?? null;
  }, [draftProjectId, projects]);

  const [text, setText] = useState('');
  const [cursorPos, setCursorPos] = useState(0);
  const [selectedAcIndex, setSelectedAcIndex] = useState(0);
  const [interjectionMode, setInterjectionMode] = useState<PromptMode>('queue');
  const [isDraggingOver, setIsDraggingOver] = useState(false);
  const [contextPopoverOpen, setContextPopoverOpen] = useState(false);
  const [addDirOpen, setAddDirOpen] = useState(false);
  const [extraDirInput, setExtraDirInput] = useState('');

  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const contextRef = useRef<HTMLDivElement>(null);
  const addDirRef = useRef<HTMLDivElement>(null);

  const isRunning =
    activeSession?.status === 'running' || activeSession?.status === 'waiting_permission';

  // Auto-focus composer when user triggers "+ New" or Ctrl+N
  useEffect(() => {
    if (composerFocusNonce > 0) {
      textareaRef.current?.focus();
    }
  }, [composerFocusNonce]);

  // Auto-resize textarea smoothly without layout thrash
  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = 'auto';
    el.style.height = `${Math.min(180, Math.max(40, el.scrollHeight))}px`;
  }, [text]);

  useEffect(() => {
    if (!contextPopoverOpen && !addDirOpen) return;
    const onDown = (e: MouseEvent) => {
      if (contextPopoverOpen && contextRef.current && !contextRef.current.contains(e.target as Node)) {
        setContextPopoverOpen(false);
      }
      if (addDirOpen && addDirRef.current && !addDirRef.current.contains(e.target as Node)) {
        setAddDirOpen(false);
      }
    };
    document.addEventListener('mousedown', onDown);
    return () => document.removeEventListener('mousedown', onDown);
  }, [contextPopoverOpen, addDirOpen]);

  const slashTrigger = useMemo(() => detectSlashTrigger(text, cursorPos), [text, cursorPos]);
  const mentionTrigger = useMemo(
    () => (slashTrigger ? null : detectMentionTrigger(text, cursorPos)),
    [slashTrigger, text, cursorPos]
  );

  useEffect(() => {
    if (mentionTrigger) {
      void ensureWorkspaceFileIndex();
    }
  }, [mentionTrigger, ensureWorkspaceFileIndex]);

  const slashMatches = useMemo(
    () => (slashTrigger ? filterSlashCommands(liveCommands, slashTrigger.query) : []),
    [slashTrigger, liveCommands]
  );
  const mentionMatches = useMemo(
    () => (mentionTrigger ? filterMentionPaths(workspaceFileIndex, mentionTrigger.query) : []),
    [mentionTrigger, workspaceFileIndex]
  );

  const activeListCount = slashTrigger
    ? slashMatches.length
    : mentionTrigger
      ? mentionMatches.length
      : 0;

  useEffect(() => {
    setSelectedAcIndex(0);
  }, [slashTrigger?.query, mentionTrigger?.query]);

  const applySlashCompletion = (name: string) => {
    if (!slashTrigger) return;
    const next = `/${name} ${text.slice(slashTrigger.endIndex).trimStart()}`;
    setText(next);
    const nextPos = name.length + 2;
    setCursorPos(nextPos);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(nextPos, nextPos);
    });
  };

  const applyMentionCompletion = (path: string) => {
    if (!mentionTrigger) return;
    const before = text.slice(0, mentionTrigger.startIndex);
    const after = text.slice(mentionTrigger.endIndex);
    const inserted = `@${path} `;
    const next = `${before}${inserted}${after}`;
    setText(next);
    const nextPos = before.length + inserted.length;
    setCursorPos(nextPos);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(nextPos, nextPos);
    });
  };

  const handleSubmit = async () => {
    if (isSendingPrompt) return;
    const hasReadyAttachment = stagedAttachments.some(
      (a) => a.uploadState === 'uploaded' || (!activeSessionId && a.uploadState === 'staged')
    );
    if (!text.trim() && !hasReadyAttachment) return;
    const toSend = text;
    setText('');
    setCursorPos(0);
    const ok = await sendPrompt(toSend, isRunning ? interjectionMode : 'auto');
    if (!ok) {
      setText((prev) => (prev ? prev : toSend));
    }
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    if (activeListCount > 0) {
      if (e.key === 'ArrowDown') {
        e.preventDefault();
        setSelectedAcIndex((i) => (i + 1) % activeListCount);
        return;
      }
      if (e.key === 'ArrowUp') {
        e.preventDefault();
        setSelectedAcIndex((i) => (i - 1 + activeListCount) % activeListCount);
        return;
      }
      if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey)) {
        e.preventDefault();
        if (slashTrigger && slashMatches[selectedAcIndex]) {
          applySlashCompletion(slashMatches[selectedAcIndex].name);
        } else if (mentionTrigger && mentionMatches[selectedAcIndex]) {
          applyMentionCompletion(mentionMatches[selectedAcIndex]);
        }
        return;
      }
      if (e.key === 'Escape') {
        e.preventDefault();
        setCursorPos(0);
        return;
      }
    }

    if (e.key === 'Escape' && isRunning) {
      e.preventDefault();
      void cancelActiveTurn();
      return;
    }

    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      void handleSubmit();
    }
  };

  const handlePaste = (e: ClipboardEvent<HTMLTextAreaElement>) => {
    const items = Array.from(e.clipboardData?.items ?? []);
    const files: File[] = [];
    for (const it of items) {
      if (it.kind === 'file') {
        const f = it.getAsFile();
        if (f) files.push(f);
      }
    }
    if (files.length > 0) {
      e.preventDefault();
      void stageFiles(files);
    }
  };

  const handleDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    setIsDraggingOver(false);
    const files = Array.from(e.dataTransfer?.files ?? []);
    if (files.length > 0) {
      void stageFiles(files);
    }
  };

  const modelOption = findConfigOption(config, ['model']);
  const thinkingOption = findConfigOption(config, [
    'thought_level',
    'thinking_level',
    'thinking',
    'reasoning_effort',
  ]);
  const modes = config?.modes ?? [];
  const currentModeId = config?.current_mode_id || activeSession?.mode || 'default';

  const hasUploading = stagedAttachments.some((a) => a.uploadState === 'uploading');
  const hasReadyAttachment = stagedAttachments.some(
    (a) => a.uploadState === 'uploaded' || (!activeSessionId && a.uploadState === 'staged')
  );
  const canSend =
    !isSendingPrompt &&
    !hasUploading &&
    (text.trim().length > 0 || hasReadyAttachment);

  const handleAddExtraDir = () => {
    if (addDraftAdditionalDir(extraDirInput)) {
      setExtraDirInput('');
    }
  };

  const handleBrowseExtraDir = async () => {
    const picked = await tauri.pickFolderDialog('Add Additional Directory');
    if (picked) {
      addDraftAdditionalDir(picked);
    }
  };

  return (
    <div className="mx-auto w-full max-w-[780px] px-4 pb-3 pt-1">
      {/* Mid-run Queued Interjections */}
      {queuedPrompts.length > 0 && (
        <div className="mb-2 space-y-1">
          {queuedPrompts.map((q, idx) => (
            <div
              key={q.queue_id}
              className="flex items-center justify-between gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12px]"
            >
              <div className="flex min-w-0 items-center gap-2">
                <span className="rounded bg-[var(--accent-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--accent-ink)]">
                  Queued #{idx + 1}
                </span>
                <span className="truncate text-[var(--ink-secondary)]">{q.text}</span>
              </div>
              <button
                type="button"
                onClick={() => void cancelQueuedPrompt(q.queue_id)}
                title="Cancel queued follow-up"
                className="rounded p-0.5 text-[var(--ink-faint)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            </div>
          ))}
        </div>
      )}

      {/* Autocomplete Popovers (/ slash commands & @ workspace files) */}
      <div className="relative">
        {slashTrigger && slashMatches.length > 0 && (
          <div
            role="listbox"
            aria-label="Slash commands"
            className="absolute bottom-full left-0 right-0 z-30 mb-1.5 max-h-60 overflow-y-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)]"
          >
            <div className="mb-1 flex items-center gap-1.5 px-2 text-[10.5px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
              <Slash className="h-3 w-3" />
              Slash Commands
            </div>
            {slashMatches.map((cmd, idx) => (
              <button
                key={cmd.name}
                type="button"
                role="option"
                aria-selected={idx === selectedAcIndex}
                onMouseDown={(e) => {
                  e.preventDefault();
                  applySlashCompletion(cmd.name);
                }}
                className={`flex w-full items-center justify-between gap-3 rounded-lg px-2.5 py-1.5 text-left text-[12.5px] transition ${
                  idx === selectedAcIndex
                    ? 'bg-[var(--bg-surface-hover)] text-[var(--ink-primary)]'
                    : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-subtle)]'
                }`}
              >
                <span className="font-mono font-medium text-[var(--accent-ink)]">/{cmd.name}</span>
                <span className="truncate text-[11.5px] text-[var(--ink-muted)]">
                  {cmd.description}
                </span>
              </button>
            ))}
          </div>
        )}

        {mentionTrigger && mentionMatches.length > 0 && (
          <div
            role="listbox"
            aria-label="Workspace file mentions"
            className="absolute bottom-full left-0 right-0 z-30 mb-1.5 max-h-60 overflow-y-auto rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)]"
          >
            <div className="mb-1 flex items-center gap-1.5 px-2 text-[10.5px] font-semibold uppercase tracking-wider text-[var(--ink-faint)]">
              <AtSign className="h-3 w-3" />
              Mention Workspace Path
            </div>
            {mentionMatches.map((path, idx) => (
              <button
                key={path}
                type="button"
                role="option"
                aria-selected={idx === selectedAcIndex}
                onMouseDown={(e) => {
                  e.preventDefault();
                  applyMentionCompletion(path);
                }}
                className={`flex w-full items-center gap-2 rounded-lg px-2.5 py-1.5 text-left font-mono text-[12px] transition ${
                  idx === selectedAcIndex
                    ? 'bg-[var(--bg-surface-hover)] text-[var(--ink-primary)]'
                    : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-subtle)]'
                }`}
              >
                <FileText className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
                <span className="truncate">{path}</span>
              </button>
            ))}
          </div>
        )}

        {/* Floating Soft-Rounded Composer Box */}
        <div
          onDragOver={(e) => {
            e.preventDefault();
            setIsDraggingOver(true);
          }}
          onDragLeave={() => setIsDraggingOver(false)}
          onDrop={handleDrop}
          className={`rounded-2xl border bg-[var(--bg-surface)] shadow-[var(--shadow-composer)] transition-colors ${
            isDraggingOver
              ? 'border-[var(--accent)] ring-2 ring-[var(--accent-soft)]'
              : 'border-[var(--border-subtle)] focus-within:border-[var(--border-strong)]'
          }`}
        >
          {/* Staged Attachments & Draft Additional Directories Strip */}
          {(stagedAttachments.length > 0 || (!activeSessionId && draftAdditionalDirs.length > 0)) && (
            <div className="flex flex-wrap gap-1.5 border-b border-[var(--border-subtle)] px-3 pt-2.5 pb-2">
              {!activeSessionId &&
                draftAdditionalDirs.map((dir) => (
                  <div
                    key={dir}
                    className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 py-1 font-mono text-[11px] text-[var(--ink-secondary)]"
                  >
                    <FolderPlus className="h-3 w-3 shrink-0 text-[var(--accent)]" />
                    <span className="max-w-[180px] truncate" title={dir}>
                      {dir}
                    </span>
                    <button
                      type="button"
                      onClick={() => removeDraftAdditionalDir(dir)}
                      aria-label={`Remove additional directory ${dir}`}
                      className="rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--danger)]"
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </div>
                ))}
              {stagedAttachments.map((att) => (
                <div
                  key={att.localId}
                  className="flex items-center gap-1.5 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 py-1 text-[11.5px]"
                >
                  <button
                    type="button"
                    onClick={() =>
                      setPreviewAttachment({
                        filename: att.filename,
                        url: att.previewUrl,
                        mimeType: att.mimeType,
                        size: att.sizeBytes,
                      })
                    }
                    className="flex items-center gap-1.5 text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
                  >
                    {att.uploadState === 'uploading' ? (
                      <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--accent)]" />
                    ) : att.kind === 'image' ? (
                      <ImageIcon className="h-3.5 w-3.5 text-[var(--accent)]" />
                    ) : (
                      <FileText className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
                    )}
                    <span className="max-w-[140px] truncate">{att.filename}</span>
                    <span className="text-[10px] text-[var(--ink-faint)]">
                      {formatBytes(att.sizeBytes)}
                    </span>
                  </button>
                  <button
                    type="button"
                    onClick={() => removeStagedAttachment(att.localId)}
                    className="rounded p-0.5 text-[var(--ink-faint)] hover:text-[var(--danger)]"
                  >
                    <X className="h-3 w-3" />
                  </button>
                </div>
              ))}
            </div>
          )}

          {/* Input Textarea */}
          <div className="px-3.5 pt-2.5 pb-1">
            <textarea
              ref={textareaRef}
              rows={1}
              value={text}
              onChange={(e) => {
                setText(e.target.value);
                setCursorPos(e.target.selectionStart ?? e.target.value.length);
              }}
              onSelect={(e) =>
                setCursorPos((e.target as HTMLTextAreaElement).selectionStart ?? text.length)
              }
              onKeyDown={handleKeyDown}
              onPaste={handlePaste}
              placeholder={
                activeSessionId
                  ? 'Ask Antigravity anything… Type / for commands or @ for files (Ctrl+V to paste images)'
                  : draftProject
                    ? `Ask Antigravity anything in ${draftProject.name}… (Enter to start, Ctrl+V to paste images)`
                    : 'Ask Antigravity anything… (Enter to start a No Project conversation, Ctrl+V to paste images)'
              }
              className="max-h-[180px] min-h-[40px] w-full resize-none bg-transparent text-[13.5px] leading-[1.55] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none"
            />
          </div>

          {/* Bottom Controls Bar */}
          <div className="flex flex-wrap items-center justify-between gap-2 px-2.5 pb-2 pt-1">
            <div className="flex flex-wrap items-center gap-1">
              <input
                ref={fileInputRef}
                type="file"
                multiple
                className="hidden"
                onChange={(e) => {
                  const files = Array.from(e.target.files ?? []);
                  if (files.length > 0) void stageFiles(files);
                  e.target.value = '';
                }}
              />
              <button
                type="button"
                onClick={() => fileInputRef.current?.click()}
                title="Attach files or screenshots"
                aria-label="Attach files"
                className="flex h-7 w-7 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <Paperclip className="h-3.5 w-3.5" strokeWidth={1.75} />
              </button>

              {/* Workspace Target Selector (editable in draft mode, read-only badge in active session) */}
              <WorkspaceTargetPicker placement="up" />

              {/* Draft-mode quick options: --sandbox & + Add Dir */}
              {!activeSessionId && (
                <>
                  <button
                    type="button"
                    aria-pressed={draftSandbox}
                    onClick={() => setDraftSandbox(!draftSandbox)}
                    title="Toggle --sandbox isolated execution pool for this new conversation"
                    className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2 text-[11.5px] font-medium transition ${
                      draftSandbox
                        ? 'border-[var(--ok)]/35 bg-[var(--ok-soft)] text-[var(--ok)]'
                        : 'border-transparent bg-[var(--bg-surface-subtle)] text-[var(--ink-muted)] hover:border-[var(--border-subtle)] hover:text-[var(--ink-primary)]'
                    }`}
                  >
                    <Shield className="h-3 w-3" strokeWidth={1.8} />
                    <span>Sandbox</span>
                  </button>

                  <div className="relative" ref={addDirRef}>
                    <button
                      type="button"
                      aria-label="Additional directories"
                      aria-expanded={addDirOpen}
                      onClick={() => setAddDirOpen((v) => !v)}
                      title="Include additional directories (--add-dir) in this new conversation"
                      className={`inline-flex h-7 items-center gap-1 rounded-lg border px-2 text-[11.5px] font-medium transition ${
                        draftAdditionalDirs.length > 0
                          ? 'border-[var(--accent)]/30 bg-[var(--accent-soft)] text-[var(--accent-ink)]'
                          : 'border-transparent bg-[var(--bg-surface-subtle)] text-[var(--ink-muted)] hover:border-[var(--border-subtle)] hover:text-[var(--ink-primary)]'
                      }`}
                    >
                      <FolderPlus className="h-3 w-3" strokeWidth={1.8} />
                      <span>
                        + Add Dir{draftAdditionalDirs.length > 0 ? ` (${draftAdditionalDirs.length})` : ''}
                      </span>
                    </button>

                    {addDirOpen && (
                      <div className="absolute bottom-full left-0 z-40 mb-1.5 w-80 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2.5 shadow-[var(--shadow-popover)]">
                        <div className="mb-1.5 flex items-center justify-between">
                          <span className="text-[11px] font-semibold text-[var(--ink-primary)]">
                            Additional Directories
                          </span>
                          {activeServer?.isLocal && (
                            <button
                              type="button"
                              onClick={() => void handleBrowseExtraDir()}
                              className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[11px] font-medium text-[var(--accent-ink)] hover:bg-[var(--accent-soft)]"
                            >
                              <FolderPlus className="h-3 w-3" />
                              Browse…
                            </button>
                          )}
                        </div>
                        <div className="flex gap-1.5">
                          <input
                            value={extraDirInput}
                            onChange={(e) => setExtraDirInput(e.target.value)}
                            onKeyDown={(e) => {
                              if (e.key === 'Enter') {
                                e.preventDefault();
                                handleAddExtraDir();
                              }
                            }}
                            placeholder="Add extra repository path…"
                            className="min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-2 py-1 font-mono text-[11px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:border-[var(--border-focus)] focus:outline-none"
                          />
                          <button
                            type="button"
                            onClick={handleAddExtraDir}
                            aria-label="Add directory"
                            className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]"
                          >
                            <Plus className="h-3.5 w-3.5" />
                          </button>
                        </div>
                        <p className="mt-1.5 mb-0 text-[10.5px] text-[var(--ink-faint)]">
                          Passed via official <code className="font-mono">--add-dir</code> when the conversation starts.
                        </p>
                      </div>
                    )}
                  </div>
                </>
              )}

              {/* Dynamic Model Selector */}
              {modelOption && modelOption.options.length > 0 && (
                <select
                  aria-label="Model"
                  value={modelOption.current_value}
                  onChange={(e) => void patchActiveSessionConfig({ model: e.target.value })}
                  className="h-7 max-w-[165px] cursor-pointer rounded-lg border border-transparent bg-[var(--bg-surface-subtle)] px-2 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:border-[var(--border-subtle)] hover:text-[var(--ink-primary)] focus:outline-none"
                >
                  {modelOption.options.map((opt) => (
                    <option
                      key={opt.value}
                      value={opt.value}
                      className="bg-[var(--bg-surface)] text-[var(--ink-primary)]"
                    >
                      {opt.label}
                    </option>
                  ))}
                </select>
              )}

              {/* Dynamic Thinking Level Selector */}
              {thinkingOption && thinkingOption.options.length > 0 && (
                <select
                  aria-label="Thinking level"
                  value={thinkingOption.current_value}
                  onChange={(e) => void patchActiveSessionConfig({ thinking_level: e.target.value })}
                  className="h-7 cursor-pointer rounded-lg border border-transparent bg-[var(--bg-surface-subtle)] px-2 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:border-[var(--border-subtle)] hover:text-[var(--ink-primary)] focus:outline-none"
                >
                  {thinkingOption.options.map((opt) => (
                    <option
                      key={opt.value}
                      value={opt.value}
                      className="bg-[var(--bg-surface)] text-[var(--ink-primary)]"
                    >
                      Think: {opt.label}
                    </option>
                  ))}
                </select>
              )}

              {/* Execution Mode Selector */}
              {modes.length > 0 && (
                <select
                  aria-label="Execution mode"
                  value={currentModeId}
                  onChange={(e) => void patchActiveSessionConfig({ mode: e.target.value })}
                  className="h-7 cursor-pointer rounded-lg border border-transparent bg-[var(--bg-surface-subtle)] px-2 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:border-[var(--border-subtle)] hover:text-[var(--ink-primary)] focus:outline-none"
                >
                  {modes.map((m) => (
                    <option
                      key={m.id}
                      value={m.id}
                      className="bg-[var(--bg-surface)] text-[var(--ink-primary)]"
                    >
                      {m.name}
                    </option>
                  ))}
                </select>
              )}

              {activeSession?.pool === 'sandbox' && (
                <span className="inline-flex h-7 items-center gap-1 rounded-lg bg-[var(--ok-soft)] px-2 text-[11px] font-medium text-[var(--ok)]">
                  <Shield className="h-3 w-3" />
                  Sandbox
                </span>
              )}
            </div>

            <div className="flex items-center gap-1.5">
              {/* Context Usage Ring (512K effective cap + 1-click /compact) */}
              {contextUsage && (
                <div className="relative" ref={contextRef}>
                  <button
                    type="button"
                    onClick={() => setContextPopoverOpen((v) => !v)}
                    title="Context window usage (512K effective cap)"
                    className="flex h-7 items-center gap-1.5 rounded-lg px-2 text-[11.5px] text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                  >
                    <ContextRing percent={contextUsage.usage_percent} />
                    <span className="font-mono text-[11px]">
                      {Math.round(contextUsage.usage_percent)}%
                    </span>
                  </button>

                  {contextPopoverOpen && (
                    <ContextPopover
                      usage={contextUsage}
                      onCompact={() => {
                        setContextPopoverOpen(false);
                        void sendPrompt('/compact', 'auto');
                      }}
                    />
                  )}
                </div>
              )}

              {/* Mid-run Queue vs Interrupt selector */}
              {isRunning && (
                <div className="flex items-center rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] p-0.5 text-[11px]">
                  <button
                    type="button"
                    onClick={() => setInterjectionMode('queue')}
                    className={`rounded-md px-2 py-0.5 font-medium transition ${
                      interjectionMode === 'queue'
                        ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                        : 'text-[var(--ink-muted)]'
                    }`}
                  >
                    Queue
                  </button>
                  <button
                    type="button"
                    onClick={() => setInterjectionMode('interrupt')}
                    className={`rounded-md px-2 py-0.5 font-medium transition ${
                      interjectionMode === 'interrupt'
                        ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                        : 'text-[var(--ink-muted)]'
                    }`}
                  >
                    Interrupt
                  </button>
                </div>
              )}

              {isRunning && (
                <button
                  type="button"
                  onClick={() => void cancelActiveTurn()}
                  title="Stop generation (Esc)"
                  aria-label="Stop generation"
                  className="flex h-7 items-center gap-1 rounded-lg border border-[var(--danger)]/35 bg-[var(--danger-soft)] px-2.5 text-[11.5px] font-medium text-[var(--danger)] transition hover:brightness-95"
                >
                  <Square className="h-3 w-3 fill-current" />
                  <span>Stop</span>
                </button>
              )}

              <button
                type="button"
                disabled={!canSend}
                onClick={() => void handleSubmit()}
                title={activeSessionId ? 'Send prompt (Enter)' : 'Start conversation & send (Enter)'}
                aria-label="Send prompt"
                className="flex h-7 w-7 items-center justify-center rounded-lg bg-[var(--ink-primary)] text-[var(--bg-surface)] transition hover:opacity-90 disabled:opacity-30"
              >
                {isSendingPrompt ? (
                  <Loader2 className="h-3.5 w-3.5 animate-spin" />
                ) : (
                  <ArrowUp className="h-4 w-4" strokeWidth={2.2} />
                )}
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}

function findConfigOption(config: SessionConfigOptions | null, keys: string[]) {
  if (!config) return null;
  const set = new Set(keys.map((k) => k.toLowerCase()));
  return (
    config.config_options.find(
      (c) => set.has(c.category.toLowerCase()) || set.has(c.id.toLowerCase())
    ) ?? null
  );
}

function ContextRing({ percent }: { percent: number }) {
  const clamped = Math.min(100, Math.max(0, percent || 0));
  const r = 6.5;
  const circ = 2 * Math.PI * r;
  const dash = circ - (clamped / 100) * circ;
  const color =
    clamped >= 80 ? 'var(--danger)' : clamped >= 60 ? 'var(--warn)' : 'var(--accent)';

  return (
    <svg width="16" height="16" viewBox="0 0 18 18" aria-hidden="true">
      <circle
        cx="9"
        cy="9"
        r={r}
        fill="none"
        stroke="var(--border-strong)"
        strokeWidth="2.1"
      />
      <circle
        cx="9"
        cy="9"
        r={r}
        fill="none"
        stroke={color}
        strokeWidth="2.1"
        strokeLinecap="round"
        strokeDasharray={circ}
        strokeDashoffset={dash}
        transform="rotate(-90 9 9)"
      />
    </svg>
  );
}

function ContextPopover({
  usage,
  onCompact,
}: {
  usage: ContextUsage;
  onCompact: () => void;
}) {
  const cap = usage.context_window_size || EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS;
  return (
    <div className="absolute bottom-9 right-0 z-40 w-64 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-3 shadow-[var(--shadow-popover)]">
      <div className="mb-2 flex items-center justify-between">
        <span className="text-[12px] font-semibold text-[var(--ink-primary)]">Context Window</span>
        <span className="font-mono text-[11px] text-[var(--ink-muted)]">
          {formatTokenCount(usage.used_tokens)} / {formatTokenCount(cap)}
        </span>
      </div>
      <div className="mb-2.5 h-1.5 w-full overflow-hidden rounded-full bg-[var(--bg-surface-hover)]">
        <div
          className="h-full rounded-full bg-[var(--accent)]"
          style={{ width: `${Math.min(100, usage.usage_percent)}%` }}
        />
      </div>
      <div className="space-y-1 text-[11.5px] text-[var(--ink-muted)]">
        <div className="flex justify-between">
          <span>Input tokens</span>
          <span className="font-mono text-[var(--ink-secondary)]">
            {formatTokenCount(usage.input_tokens)}
          </span>
        </div>
        <div className="flex justify-between">
          <span>Cached read</span>
          <span className="font-mono text-[var(--ink-secondary)]">
            {formatTokenCount(usage.cached_read_tokens)}
          </span>
        </div>
        <div className="flex justify-between">
          <span>Output & thinking</span>
          <span className="font-mono text-[var(--ink-secondary)]">
            {formatTokenCount(usage.output_tokens + usage.thought_tokens)}
          </span>
        </div>
      </div>
      <p className="mt-2 text-[10.5px] text-[var(--ink-faint)]">
        Normalized to Antigravity&apos;s 512K effective compaction limit.
      </p>
      <button
        type="button"
        onClick={onCompact}
        className="mt-2.5 flex w-full items-center justify-center gap-1.5 rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface-subtle)] py-1.5 text-[12px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
      >
        <Sparkles className="h-3.5 w-3.5 text-[var(--accent)]" />
        <span>Run /compact now</span>
      </button>
    </div>
  );
}
