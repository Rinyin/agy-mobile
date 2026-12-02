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
  ArrowRight,
  ArrowUp,
  AtSign,
  Check,
  ChevronDown,
  Copy,
  FileText,
  FolderPlus,
  Gauge,
  Image as ImageIcon,
  Loader2,
  MessageSquarePlus,
  Monitor,
  Paperclip,
  Plus,
  Send,
  Server,
  Shield,
  ShieldCheck,
  Slash,
  Sparkles,
  Square,
  X,
  Zap,
} from 'lucide-react';
import * as tauri from '../api/tauri';
import {
  PROJECT_FILTER_NONE,
  applyRecentConfigToTemplate,
  findModelConfigOption,
  findThinkingConfigOption,
  sessionKey,
  useAppStore,
} from '../state/useAppStore';
import type {
  ContextUsage,
  ProjectSummary,
  QueuedPromptItem,
  SessionMetrics,
  SessionSummary,
  SlashCommandItem,
} from '../types/models';
import {
  clipboardAttachmentToFile,
  extractClipboardFiles,
} from '../utils/clipboardPaste';
import {
  EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS,
  calculateCacheStats,
  formatBytes,
  formatDurationMs,
  formatPercent1,
  formatTokenCount,
  formatTps,
} from '../utils/format';
import {
  detectMentionTrigger,
  detectSlashTrigger,
  filterMentionPaths,
  filterSlashCommands,
} from '../utils/mentionFilter';
import { BranchSwitcher } from './BranchSwitcher';
import { MarkdownBlock } from './MarkdownBlock';
import { WorkspaceTargetPicker } from './WorkspaceTargetPicker';

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_COMMANDS: SlashCommandItem[] = [];
const EMPTY_QUEUED: QueuedPromptItem[] = [];

function formatModeLabel(modeId: string, fallbackName: string): string {
  const low = modeId.toLowerCase();
  if (low === 'bypass' || low === 'allow-all' || low === 'auto_approve_all') return '完全访问';
  if (low === 'default') return '默认';
  if (low === 'auto' || low === 'auto_edit' || low === 'auto-edit') return '自动';
  if (low === 'edit' || low === 'edit_only' || low === 'edit-only') return '仅编辑';
  if (low === 'plan' || low === 'read_only' || low === 'read-only') return '计划';
  return fallbackName || modeId;
}

function formatThinkingShortLabel(value: string, label: string): string {
  const low = (value || label).toLowerCase();
  if (low === 'low' || low === 'minimal' || low === 'light') return '轻度';
  if (low === 'medium' || low === 'med' || low === 'normal') return '中度';
  if (low === 'high') return '深度';
  if (low === 'extra' || low === 'xhigh' || low === 'max' || low === 'extra_high') return '极高';
  return label || value;
}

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
  const composerDraftText = useAppStore((s) => s.composerDraftText);
  const composerDraftNonce = useAppStore((s) => s.composerDraftNonce);
  const stagedAttachments = useAppStore((s) => s.stagedAttachments);
  const isSendingPrompt = useAppStore((s) => s.isSendingPrompt);
  const workspaceFileIndex = useAppStore((s) => s.workspaceFileIndex);
  const btwCard = useAppStore((s) => s.btwCard);

  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const config = useAppStore((s) => (key ? s.configBySession[key] : undefined)) ?? null;
  const configTemplate =
    useAppStore((s) => s.configTemplateByServer[s.activeServerId]) ?? null;
  const recentModelConfig = useAppStore(
    (s) => s.lastModelConfigByServer[s.activeServerId]
  );
  const liveCommands = useAppStore((s) => (key ? s.commandsBySession[key] : undefined)) ?? EMPTY_COMMANDS;
  const contextUsage = useAppStore((s) => (key ? s.contextUsageBySession[key] : undefined)) ?? null;
  const sessionMetrics = useAppStore((s) => (key ? s.metricsBySession[key] : undefined)) ?? null;
  const queuedPrompts = useAppStore((s) => (key ? s.queuedPromptsBySession[key] : undefined)) ?? EMPTY_QUEUED;
  const isParked = useAppStore((s) => (key ? Boolean(s.parkedBySession[key]) : false));

  const setDraftSandbox = useAppStore((s) => s.setDraftSandbox);
  const setDraftModelConfig = useAppStore((s) => s.setDraftModelConfig);
  const addDraftAdditionalDir = useAppStore((s) => s.addDraftAdditionalDir);
  const removeDraftAdditionalDir = useAppStore((s) => s.removeDraftAdditionalDir);
  const stageFiles = useAppStore((s) => s.stageFiles);
  const removeStagedAttachment = useAppStore((s) => s.removeStagedAttachment);
  const sendPrompt = useAppStore((s) => s.sendPrompt);
  const cancelActiveTurn = useAppStore((s) => s.cancelActiveTurn);
  const cancelQueuedPrompt = useAppStore((s) => s.cancelQueuedPrompt);
  const sendQueuedPromptNow = useAppStore((s) => s.sendQueuedPromptNow);
  const patchActiveSessionConfig = useAppStore((s) => s.patchActiveSessionConfig);
  const ensureWorkspaceFileIndex = useAppStore((s) => s.ensureWorkspaceFileIndex);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);
  const dismissBtwCard = useAppStore((s) => s.dismissBtwCard);
  const sendBtwToMain = useAppStore((s) => s.sendBtwToMain);
  const pushToast = useAppStore((s) => s.pushToast);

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
  const [isDraggingOver, setIsDraggingOver] = useState(false);

  // Custom rounded popovers (zero native <select>!)
  const [plusMenuOpen, setPlusMenuOpen] = useState(false);
  const [modeMenuOpen, setModeMenuOpen] = useState(false);
  const [modelMenuOpen, setModelMenuOpen] = useState(false);
  const [contextPopoverOpen, setContextPopoverOpen] = useState(false);
  const [extraDirInput, setExtraDirInput] = useState('');
  const [btwCopied, setBtwCopied] = useState(false);

  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const plusRef = useRef<HTMLDivElement>(null);
  const modeRef = useRef<HTMLDivElement>(null);
  const modelRef = useRef<HTMLDivElement>(null);
  const contextRef = useRef<HTMLDivElement>(null);

  const isRunning =
    !isParked &&
    !activeSession?.parked_waiting_subagents &&
    (activeSession?.status === 'running' || activeSession?.status === 'waiting_permission');

  // Auto-focus composer when user triggers "+ New" / Ctrl+N
  useEffect(() => {
    if (composerFocusNonce > 0) {
      textareaRef.current?.focus();
    }
  }, [composerFocusNonce]);

  // Dismiss open popovers cleanly when switching server or conversation/draft
  useEffect(() => {
    setPlusMenuOpen(false);
    setModeMenuOpen(false);
    setModelMenuOpen(false);
    setContextPopoverOpen(false);
  }, [activeServerId, activeSessionId]);

  // Restore text from Rewind / Cancel-to-Draft
  useEffect(() => {
    if (composerDraftNonce > 0) {
      setText(composerDraftText);
      const pos = composerDraftText.length;
      setCursorPos(pos);
      requestAnimationFrame(() => {
        textareaRef.current?.focus();
        textareaRef.current?.setSelectionRange(pos, pos);
      });
    }
  }, [composerDraftNonce, composerDraftText]);

  // Auto-resize textarea smoothly
  useEffect(() => {
    const el = textareaRef.current;
    if (!el) return;
    el.style.height = 'auto';
    el.style.height = `${Math.min(180, Math.max(44, el.scrollHeight))}px`;
  }, [text]);

  // Close custom popovers on outside click / Esc
  useEffect(() => {
    if (!plusMenuOpen && !modeMenuOpen && !modelMenuOpen && !contextPopoverOpen) return;
    const onDown = (e: MouseEvent) => {
      const target = e.target as Node;
      if (plusMenuOpen && plusRef.current && !plusRef.current.contains(target)) {
        setPlusMenuOpen(false);
      }
      if (modeMenuOpen && modeRef.current && !modeRef.current.contains(target)) {
        setModeMenuOpen(false);
      }
      if (modelMenuOpen && modelRef.current && !modelRef.current.contains(target)) {
        setModelMenuOpen(false);
      }
      if (contextPopoverOpen && contextRef.current && !contextRef.current.contains(target)) {
        setContextPopoverOpen(false);
      }
    };
    const onKey = (e: KeyboardEvent | globalThis.KeyboardEvent) => {
      if (e.key === 'Escape') {
        setPlusMenuOpen(false);
        setModeMenuOpen(false);
        setModelMenuOpen(false);
        setContextPopoverOpen(false);
      }
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [plusMenuOpen, modeMenuOpen, modelMenuOpen, contextPopoverOpen]);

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
    const trimmed = text.trim();
    const isBtw = /^\/btw(?:\s|$)/i.test(trimmed);
    if (isSendingPrompt && !isBtw) return;
    const hasReadyAttachment = stagedAttachments.some(
      (a) => a.uploadState === 'uploaded' || (!activeSessionId && a.uploadState === 'staged')
    );
    if (!trimmed && !hasReadyAttachment) return;
    const toSend = text;
    setText('');
    setCursorPos(0);
    // CRITICAL: Always use mode: 'auto' (immediate ACP steering right after current tool call — never stuck in queue!)
    const ok = await sendPrompt(toSend, 'auto');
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
    const { files, hasPlainText } = extractClipboardFiles(e.clipboardData);
    if (files.length > 0) {
      e.preventDefault();
      void stageFiles(files);
      return;
    }

    if (!hasPlainText) {
      void tauri
        .readClipboardAttachments()
        .then((atts) => {
          if (!atts || atts.length === 0) return;
          const now = new Date();
          const nativeFiles = atts.map((att, idx) => clipboardAttachmentToFile(att, now, idx));
          void stageFiles(nativeFiles);
        })
        .catch(() => {
          // ignore native clipboard read errors quietly
        });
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

  const effectiveConfig = useMemo(
    () =>
      activeSessionId
        ? config
        : applyRecentConfigToTemplate(configTemplate, recentModelConfig),
    [activeSessionId, config, configTemplate, recentModelConfig]
  );
  const modelOption = findModelConfigOption(effectiveConfig);
  const thinkingOption = findThinkingConfigOption(effectiveConfig);
  const modes = activeSessionId ? (config?.modes ?? []) : [];
  const isBypassActive =
    Boolean(activeSession?.auto_approve_all) ||
    Boolean(config?.auto_approve_all) ||
    activeSession?.mode === 'bypass' ||
    config?.current_mode_id === 'bypass';
  const currentModeId = isBypassActive
    ? 'bypass'
    : config?.current_mode_id || activeSession?.mode || 'default';

  const modeOptions = useMemo(() => {
    const base = modes.filter((m) => m.id !== 'bypass');
    const normalized =
      base.length > 0
        ? base
        : [{ id: 'default', name: '默认', description: '编辑文件或执行命令前先询问确认' }];
    return [
      ...normalized,
      {
        id: 'bypass',
        name: '完全访问 (全部允许)',
        description: '本会话自动批准所有文件修改与命令执行',
      },
    ];
  }, [modes]);

  const activeModeObj =
    modeOptions.find((m) => m.id === currentModeId) ?? modeOptions[0];
  const activeModeDisplay = formatModeLabel(currentModeId, activeModeObj?.name || '默认');

  const activeModelChoice = modelOption?.options.find(
    (o) => o.value === modelOption.current_value
  );
  const activeThinkingChoice = thinkingOption?.options.find(
    (o) => o.value === thinkingOption.current_value
  );
  const hasModelOrThinking = Boolean(
    (modelOption && modelOption.options.length > 0) ||
      (thinkingOption && thinkingOption.options.length > 0)
  );

  const resolvedMetrics = sessionMetrics ?? activeSession?.metrics ?? null;

  const hasUploading = stagedAttachments.some((a) => a.uploadState === 'uploading');
  const hasReadyAttachment = stagedAttachments.some(
    (a) => a.uploadState === 'uploaded' || (!activeSessionId && a.uploadState === 'staged')
  );
  const hasDraftInput = text.trim().length > 0 || hasReadyAttachment;
  const canSend =
    (!isSendingPrompt || /^\/btw(?:\s|$)/i.test(text.trim())) &&
    !hasUploading &&
    hasDraftInput;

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

  const handleCopyBtw = async () => {
    if (!btwCard?.answer) return;
    try {
      await navigator.clipboard.writeText(btwCard.answer);
      setBtwCopied(true);
      setTimeout(() => setBtwCopied(false), 1800);
    } catch {
      pushToast({ kind: 'error', title: '复制失败' });
    }
  };

  const serverLabel = activeServer?.isLocal ? '此计算机' : activeServer?.name || '此计算机';

  return (
    <div className="mx-auto w-full max-w-[740px] px-5 pb-4 pt-1">
      {/* Floating Dismissible /btw Side-Question Answer Card */}
      {btwCard && (
        <div
          data-testid="btw-card"
          className="mb-2.5 overflow-hidden rounded-2xl border border-[var(--border-card)] bg-[var(--bg-surface)] shadow-[var(--shadow-popover)]"
        >
          <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)]/75 px-3.5 py-2">
            <div className="flex min-w-0 items-center gap-2">
              <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--accent-soft)] px-2 py-0.5 text-[11px] font-medium text-[var(--accent-ink)]">
                <Sparkles className="h-3 w-3" />
                <span>/btw</span>
              </span>
              <span className="truncate text-[12.5px] font-medium text-[var(--ink-primary)]">
                {btwCard.question}
              </span>
              {btwCard.durationMs ? (
                <span className="shrink-0 font-mono text-[10.5px] text-[var(--ink-faint)]">
                  {formatDurationMs(btwCard.durationMs)}
                </span>
              ) : null}
            </div>
            <button
              type="button"
              onClick={dismissBtwCard}
              aria-label="Dismiss BTW answer"
              className="flex h-6 w-6 shrink-0 items-center justify-center rounded-full text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>

          <div className="max-h-56 overflow-y-auto px-4 py-3 text-[13.5px]">
            {btwCard.status === 'loading' ? (
              <div className="flex items-center gap-2 text-[12.5px] text-[var(--ink-muted)]">
                <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--accent)]" />
                <span>正在独立思考，不打断主任务、不污染主对话上下文…</span>
              </div>
            ) : btwCard.status === 'error' ? (
              <div className="text-[12.5px] text-[var(--danger)]">{btwCard.error}</div>
            ) : (
              <MarkdownBlock text={btwCard.answer} />
            )}
          </div>

          {btwCard.status === 'done' && (
            <div className="flex items-center justify-end gap-1.5 border-t border-[var(--border-subtle)] px-3 py-1.5">
              <button
                type="button"
                onClick={() => void handleCopyBtw()}
                className="inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11.5px] text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                {btwCopied ? (
                  <>
                    <Check className="h-3 w-3 text-[var(--ok)]" />
                    <span>已复制</span>
                  </>
                ) : (
                  <>
                    <Copy className="h-3 w-3" />
                    <span>复制回答</span>
                  </>
                )}
              </button>
              <button
                type="button"
                onClick={() => void sendBtwToMain()}
                className="inline-flex items-center gap-1 rounded-lg bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
              >
                <ArrowRight className="h-3 w-3" />
                <span>转为主对话</span>
              </button>
            </div>
          )}
        </div>
      )}

      {/* Queued Prompts Strip — each item has 1-click "立即发送" + Cancel */}
      {queuedPrompts.length > 0 && (
        <div className="mb-2 space-y-1.5" data-testid="queued-prompts-strip">
          {queuedPrompts.map((q, idx) => (
            <div
              key={q.queue_id}
              className="flex items-center justify-between gap-2 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[12px]"
            >
              <div className="flex min-w-0 items-center gap-2">
                <span className="shrink-0 rounded-full bg-[var(--accent-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--accent-ink)]">
                  排队 #{idx + 1}
                </span>
                <span className="truncate text-[var(--ink-secondary)]">{q.text}</span>
              </div>
              <div className="flex shrink-0 items-center gap-1">
                <button
                  type="button"
                  data-testid={`send-queued-now-${q.queue_id}`}
                  onClick={() => void sendQueuedPromptNow(q.queue_id)}
                  className="inline-flex items-center gap-1 rounded-full bg-[var(--ink-primary)] px-2.5 py-0.5 text-[11px] font-medium text-[var(--bg-surface)] transition hover:opacity-90"
                >
                  <Send className="h-2.5 w-2.5" />
                  <span>立即发送</span>
                </button>
                <button
                  type="button"
                  onClick={() => void cancelQueuedPrompt(q.queue_id)}
                  title="取消排队消息"
                  aria-label="Cancel queued prompt"
                  className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                >
                  <X className="h-3.5 w-3.5" />
                </button>
              </div>
            </div>
          ))}
        </div>
      )}

      {/* Autocomplete & 2-Layer Docked Rounded Composer */}
      <div className="relative">
        {slashTrigger && slashMatches.length > 0 && (
          <div
            role="listbox"
            aria-label="Slash commands"
            className="absolute bottom-full left-0 right-0 z-30 mb-2 max-h-60 overflow-y-auto rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)]"
          >
            <div className="mb-1 flex items-center gap-1.5 px-2.5 text-[11px] font-medium text-[var(--ink-faint)]">
              <Slash className="h-3 w-3" />
              <span>命令</span>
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
                className={`flex w-full items-center justify-between gap-3 rounded-xl px-2.5 py-1.5 text-left text-[12.5px] transition ${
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
            className="absolute bottom-full left-0 right-0 z-30 mb-2 max-h-60 overflow-y-auto rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)]"
          >
            <div className="mb-1 flex items-center gap-1.5 px-2.5 text-[11px] font-medium text-[var(--ink-faint)]">
              <AtSign className="h-3 w-3" />
              <span>引用工作区文件</span>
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
                className={`flex w-full items-center gap-2 rounded-xl px-2.5 py-1.5 text-left font-mono text-[12px] transition ${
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

        {/* LAYER 1: Top Docked Context Strip (tucked seamlessly behind top edge of main card) */}
        <div
          data-testid="composer-context-strip"
          className="mx-2.5 -mb-3 flex items-center justify-between gap-2 rounded-t-[16px] border border-b-0 border-[var(--border-card)] bg-[var(--bg-surface-subtle)] px-3.5 pt-2 pb-4 text-[12.5px]"
        >
          <div className="flex min-w-0 items-center gap-2.5">
            <span className="inline-flex shrink-0 items-center gap-1.5 text-[var(--ink-secondary)]">
              {activeServer?.isLocal !== false ? (
                <Monitor className="h-3.5 w-3.5 text-[var(--ink-muted)]" strokeWidth={1.65} />
              ) : (
                <Server className="h-3.5 w-3.5 text-[var(--ink-muted)]" strokeWidth={1.65} />
              )}
              <span className="max-w-[110px] truncate">{serverLabel}</span>
            </span>

            <WorkspaceTargetPicker placement="up" variant="strip" />

            <BranchSwitcher placement="up" />

            {(activeSession?.pool === 'sandbox' || (!activeSessionId && draftSandbox)) && (
              <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--ok-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--ok)]">
                <Shield className="h-3 w-3" />
                <span>Sandbox</span>
              </span>
            )}
          </div>

          <div className="flex shrink-0 items-center gap-2">
            {(contextUsage || resolvedMetrics) && (
              <div className="relative" ref={contextRef}>
                <button
                  type="button"
                  aria-label="Context and performance analytics"
                  onClick={() => setContextPopoverOpen((v) => !v)}
                  title="上下文占用、TPS 与缓存统计"
                  className="flex h-6 items-center gap-1.5 rounded-full px-2 text-[11.5px] text-[var(--ink-muted)] transition hover:bg-black/[0.04] hover:text-[var(--ink-primary)] dark:hover:bg-white/[0.06]"
                >
                  {contextUsage ? (
                    <>
                      <ContextRing percent={contextUsage.usage_percent} />
                      <span className="font-mono text-[11px]">
                        {Math.round(contextUsage.usage_percent)}%
                      </span>
                    </>
                  ) : (
                    <>
                      <Gauge className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
                      <span className="font-mono text-[11px]">
                        {resolvedMetrics &&
                        (resolvedMetrics.last_generation_tps > 0 || resolvedMetrics.last_tps > 0)
                          ? formatTps(
                              resolvedMetrics.last_generation_tps > 0
                                ? resolvedMetrics.last_generation_tps
                                : resolvedMetrics.last_tps
                            )
                          : '统计'}
                      </span>
                    </>
                  )}
                </button>

                {contextPopoverOpen && (
                  <ContextPopover
                    usage={contextUsage}
                    metrics={resolvedMetrics}
                    onCompact={() => {
                      setContextPopoverOpen(false);
                      void sendPrompt('/compact', 'auto');
                    }}
                  />
                )}
              </div>
            )}
          </div>
        </div>

        {/* LAYER 2: Main Soft-Rounded Composer Card */}
        <div
          onDragOver={(e) => {
            e.preventDefault();
            setIsDraggingOver(true);
          }}
          onDragLeave={() => setIsDraggingOver(false)}
          onDrop={handleDrop}
          className={`relative z-10 rounded-[22px] border bg-[var(--bg-surface)] shadow-[var(--shadow-composer)] transition-colors ${
            isDraggingOver
              ? 'border-[var(--accent)] ring-2 ring-[var(--accent-soft)]'
              : 'border-[var(--border-card)] focus-within:border-[var(--border-strong)]'
          }`}
        >
          {/* Optional Staged Attachments & Draft Additional Directories */}
          {(stagedAttachments.length > 0 || (!activeSessionId && draftAdditionalDirs.length > 0)) && (
            <div className="flex flex-wrap gap-1.5 border-b border-[var(--border-subtle)] px-3.5 pt-2.5 pb-2">
              {!activeSessionId &&
                draftAdditionalDirs.map((dir) => (
                  <div
                    key={dir}
                    className="flex items-center gap-1.5 rounded-xl bg-[var(--bg-surface-subtle)] px-2.5 py-1 font-mono text-[11px] text-[var(--ink-secondary)]"
                  >
                    <FolderPlus className="h-3 w-3 shrink-0 text-[var(--ink-muted)]" />
                    <span className="max-w-[180px] truncate" title={dir}>
                      {dir}
                    </span>
                    <button
                      type="button"
                      onClick={() => removeDraftAdditionalDir(dir)}
                      aria-label={`Remove additional directory ${dir}`}
                      className="rounded-full p-0.5 text-[var(--ink-faint)] hover:text-[var(--danger)]"
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </div>
                ))}
              {stagedAttachments.map((att) => (
                <div
                  key={att.localId}
                  data-testid="staged-attachment-chip"
                  className={`flex items-center gap-2 rounded-xl border bg-[var(--bg-surface-subtle)] px-2 py-1 text-[11.5px] ${
                    att.uploadState === 'failed'
                      ? 'border-[var(--danger)]/50'
                      : 'border-[var(--border-subtle)]'
                  }`}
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
                    className="flex items-center gap-2 text-left text-[var(--ink-secondary)] hover:text-[var(--ink-primary)]"
                  >
                    {att.kind === 'image' && att.previewUrl ? (
                      <span className="relative h-8 w-8 shrink-0 overflow-hidden rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)]">
                        <img
                          src={att.previewUrl}
                          alt={att.filename}
                          className="h-full w-full object-cover"
                        />
                        {att.uploadState === 'uploading' && (
                          <span
                            aria-label="Uploading attachment"
                            className="absolute inset-0 flex items-center justify-center bg-black/45"
                          >
                            <Loader2 className="h-3.5 w-3.5 animate-spin text-white" />
                          </span>
                        )}
                      </span>
                    ) : att.uploadState === 'uploading' ? (
                      <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]" />
                    ) : att.kind === 'image' ? (
                      <ImageIcon className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                    ) : (
                      <FileText className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
                    )}
                    <span className="flex min-w-0 flex-col">
                      <span className="max-w-[140px] truncate font-medium leading-tight">
                        {att.filename}
                      </span>
                      <span className="text-[10px] leading-tight text-[var(--ink-faint)]">
                        {att.uploadState === 'failed'
                          ? '上传失败'
                          : att.uploadState === 'uploading'
                            ? '上传中…'
                            : formatBytes(att.sizeBytes)}
                      </span>
                    </span>
                  </button>
                  <button
                    type="button"
                    aria-label={`Remove ${att.filename}`}
                    onClick={() => removeStagedAttachment(att.localId)}
                    className="rounded-full p-0.5 text-[var(--ink-faint)] hover:text-[var(--danger)]"
                  >
                    <X className="h-3 w-3" />
                  </button>
                </div>
              ))}
            </div>
          )}

          {/* Spacious Input Textarea */}
          <div className="px-4 pt-3.5 pb-1.5">
            <textarea
              ref={textareaRef}
              rows={1}
              aria-label="Prompt input"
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
                  ? '随心输入…（/ 命令 · /btw 侧边提问 · @ 文件）'
                  : draftProject
                    ? `在 ${draftProject.name} 中随心输入…`
                    : '随心输入…'
              }
              className="max-h-[180px] min-h-[44px] w-full resize-none bg-transparent text-[14px] leading-[1.6] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none"
            />
          </div>

          {/* STRICT SINGLE-ROW BOTTOM TOOLBAR (never wraps into 2 rows!) */}
          <div
            data-testid="composer-bottom-bar"
            className="flex flex-nowrap items-center justify-between gap-2 px-3 pb-2.5 pt-1"
          >
            {/* Left Group: + Menu & Execution Mode Soft Button */}
            <div className="flex min-w-0 shrink-0 items-center gap-1">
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

              {/* Circular + Menu Button */}
              <div className="relative" ref={plusRef}>
                <button
                  type="button"
                  aria-label="Composer actions"
                  aria-expanded={plusMenuOpen}
                  onClick={() => {
                    setModeMenuOpen(false);
                    setModelMenuOpen(false);
                    setPlusMenuOpen((v) => !v);
                  }}
                  title="附件、/btw 与会话选项"
                  className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--ink-secondary)] transition hover:bg-black/[0.05] hover:text-[var(--ink-primary)] dark:hover:bg-white/[0.07]"
                >
                  <Plus className="h-[18px] w-[18px]" strokeWidth={1.8} />
                </button>

                {plusMenuOpen && (
                  <div
                    data-testid="composer-plus-menu"
                    className="absolute bottom-full left-0 z-40 mb-2 w-[276px] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)]"
                  >
                    <button
                      type="button"
                      onClick={() => {
                        setPlusMenuOpen(false);
                        fileInputRef.current?.click();
                      }}
                      className="flex w-full items-center gap-2.5 rounded-xl px-2.5 py-2 text-left text-[12.5px] text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
                    >
                      <Paperclip className="h-4 w-4 text-[var(--ink-muted)]" strokeWidth={1.7} />
                      <span>上传图片或文件</span>
                    </button>

                    <button
                      type="button"
                      onClick={() => {
                        setPlusMenuOpen(false);
                        setText((prev) => (prev.trimStart().startsWith('/btw') ? prev : `/btw ${prev}`));
                        requestAnimationFrame(() => textareaRef.current?.focus());
                      }}
                      className="flex w-full items-center gap-2.5 rounded-xl px-2.5 py-2 text-left text-[12.5px] text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
                    >
                      <MessageSquarePlus className="h-4 w-4 text-[var(--accent)]" strokeWidth={1.7} />
                      <div className="min-w-0">
                        <div className="leading-tight">临时侧边提问 (/btw)</div>
                        <div className="text-[10.5px] text-[var(--ink-faint)]">
                          不打断主任务、不污染主上下文
                        </div>
                      </div>
                    </button>

                    {!activeSessionId && (
                      <>
                        <div className="my-1.5 border-t border-[var(--border-subtle)]" />

                        <button
                          type="button"
                          role="menuitemcheckbox"
                          aria-checked={draftSandbox}
                          aria-label="Sandbox"
                          onClick={() => setDraftSandbox(!draftSandbox)}
                          className="flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left text-[12.5px] text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
                        >
                          <span className="flex items-center gap-2.5">
                            <Shield className="h-4 w-4 text-[var(--ok)]" strokeWidth={1.7} />
                            <span>Sandbox 隔离模式</span>
                          </span>
                          <span
                            className={`flex h-4 w-4 items-center justify-center rounded-md border ${
                              draftSandbox
                                ? 'border-[var(--ok)] bg-[var(--ok)] text-white'
                                : 'border-[var(--border-strong)]'
                            }`}
                          >
                            {draftSandbox && <Check className="h-3 w-3" strokeWidth={2.5} />}
                          </span>
                        </button>

                        <div className="mt-1 rounded-xl bg-[var(--bg-surface-subtle)] p-2">
                          <div className="mb-1.5 flex items-center justify-between">
                            <span className="text-[11px] font-medium text-[var(--ink-secondary)]">
                              附加目录 (--add-dir)
                            </span>
                            {activeServer?.isLocal && (
                              <button
                                type="button"
                                onClick={() => void handleBrowseExtraDir()}
                                className="inline-flex items-center gap-1 rounded-md px-1.5 py-0.5 text-[11px] font-medium text-[var(--accent-ink)] hover:bg-[var(--accent-soft)]"
                              >
                                <FolderPlus className="h-3 w-3" />
                                <span>浏览…</span>
                              </button>
                            )}
                          </div>
                          <div className="flex gap-1">
                            <input
                              value={extraDirInput}
                              onChange={(e) => setExtraDirInput(e.target.value)}
                              onKeyDown={(e) => {
                                if (e.key === 'Enter') {
                                  e.preventDefault();
                                  handleAddExtraDir();
                                }
                              }}
                              placeholder="添加额外目录路径…"
                              className="min-w-0 flex-1 rounded-lg border border-[var(--border-subtle)] bg-[var(--bg-surface)] px-2 py-1 font-mono text-[11px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none"
                            />
                            <button
                              type="button"
                              onClick={handleAddExtraDir}
                              aria-label="Add directory"
                              className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg bg-[var(--bg-surface)] text-[var(--ink-primary)] ring-1 ring-[var(--border-subtle)] hover:bg-[var(--bg-surface-hover)]"
                            >
                              <Plus className="h-3.5 w-3.5" />
                            </button>
                          </div>
                        </div>
                      </>
                    )}
                  </div>
                )}
              </div>

              {/* Execution Mode Soft Button (Codex-style calm amber for Full Access, custom rounded popover) */}
              {(activeSessionId || modes.length > 0) && (
                <div className="relative" ref={modeRef}>
                  <button
                    type="button"
                    data-testid={isBypassActive ? 'allow-all-pill' : 'execution-mode-trigger'}
                    aria-label="Execution mode"
                    aria-expanded={modeMenuOpen}
                    onClick={() => {
                      setPlusMenuOpen(false);
                      setModelMenuOpen(false);
                      setModeMenuOpen((v) => !v);
                    }}
                    className={`flex h-8 items-center gap-1.5 rounded-xl px-2.5 text-[13px] font-medium transition ${
                      isBypassActive
                        ? 'text-[var(--access-full)] hover:bg-[var(--access-full-soft)]'
                        : 'text-[var(--ink-secondary)] hover:bg-black/[0.04] hover:text-[var(--ink-primary)] dark:hover:bg-white/[0.06]'
                    }`}
                  >
                    {isBypassActive && <ShieldCheck className="h-3.5 w-3.5 shrink-0" strokeWidth={1.85} />}
                    <span className="whitespace-nowrap">{activeModeDisplay}</span>
                  </button>

                  {modeMenuOpen && (
                    <div
                      data-testid="execution-mode-popover"
                      className="absolute bottom-full left-0 z-40 mb-2 w-[272px] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-[var(--shadow-popover)]"
                    >
                      <div className="px-2.5 py-1 text-[11px] font-medium text-[var(--ink-faint)]">
                        执行权限模式
                      </div>
                      <div className="space-y-0.5">
                        {modeOptions.map((m) => {
                          const selected = m.id === currentModeId;
                          const isBypassOpt = m.id === 'bypass';
                          return (
                            <button
                              key={m.id}
                              type="button"
                              onClick={() => {
                                setModeMenuOpen(false);
                                if (isBypassOpt) {
                                  void patchActiveSessionConfig({
                                    mode: 'bypass',
                                    auto_approve_all: true,
                                  });
                                } else {
                                  void patchActiveSessionConfig({
                                    mode: m.id,
                                    auto_approve_all: false,
                                  });
                                }
                              }}
                              className={`flex w-full items-start justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition ${
                                selected
                                  ? isBypassOpt
                                    ? 'bg-[var(--access-full-soft)] text-[var(--access-full)]'
                                    : 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                                  : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                              }`}
                            >
                              <div className="min-w-0">
                                <div className="flex items-center gap-1.5 text-[12.5px] font-medium">
                                  {isBypassOpt && <ShieldCheck className="h-3.5 w-3.5 shrink-0" />}
                                  <span>{isBypassOpt ? '完全访问 (全部允许)' : formatModeLabel(m.id, m.name)}</span>
                                </div>
                                {m.description && (
                                  <div className="mt-0.5 text-[11px] text-[var(--ink-faint)]">
                                    {m.description}
                                  </div>
                                )}
                              </div>
                              {selected && <Check className="mt-0.5 h-3.5 w-3.5 shrink-0" />}
                            </button>
                          );
                        })}
                      </div>
                    </div>
                  )}
                </div>
              )}
            </div>

            {/* Right Group (ALWAYS pinned strictly to far bottom-right!): Unified Model+Thinking & Circular Send/Stop */}
            <div className="flex shrink-0 items-center gap-2">
              {hasModelOrThinking && (
                <div className="relative" ref={modelRef}>
                  <button
                    type="button"
                    data-testid="model-thinking-trigger"
                    aria-label="Model and thinking level"
                    aria-expanded={modelMenuOpen}
                    onClick={() => {
                      setPlusMenuOpen(false);
                      setModeMenuOpen(false);
                      setModelMenuOpen((v) => !v);
                    }}
                    className="flex h-8 max-w-[230px] items-center gap-1.5 rounded-xl px-2.5 text-[13px] transition hover:bg-black/[0.04] dark:hover:bg-white/[0.06]"
                  >
                    <span className="truncate font-normal text-[var(--ink-secondary)]">
                      {activeModelChoice?.label ||
                        activeSession?.model ||
                        recentModelConfig?.model ||
                        'Model'}
                    </span>
                    {activeThinkingChoice && (
                      <span className="shrink-0 text-[var(--ink-faint)]">
                        {formatThinkingShortLabel(
                          activeThinkingChoice.value,
                          activeThinkingChoice.label
                        )}
                      </span>
                    )}
                    <ChevronDown className="h-3 w-3 shrink-0 text-[var(--ink-faint)]" />
                  </button>

                  {modelMenuOpen && (
                    <div
                      data-testid="model-thinking-popover"
                      className="absolute bottom-full right-0 z-40 mb-2 w-[304px] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-2 shadow-[var(--shadow-popover)]"
                    >
                      {modelOption && modelOption.options.length > 0 && (
                        <div>
                          <div className="px-2 py-1 text-[11px] font-medium text-[var(--ink-faint)]">
                            选择模型
                          </div>
                          <div className="max-h-52 space-y-0.5 overflow-y-auto">
                            {modelOption.options.map((opt) => {
                              const selected = opt.value === modelOption.current_value;
                              return (
                                <button
                                  key={opt.value}
                                  type="button"
                                  role="option"
                                  aria-selected={selected}
                                  onClick={() => {
                                    if (activeSessionId) {
                                      void patchActiveSessionConfig({ model: opt.value });
                                    } else {
                                      setDraftModelConfig({ model: opt.value });
                                    }
                                  }}
                                  className={`flex w-full items-center justify-between gap-2 rounded-xl px-2.5 py-2 text-left transition ${
                                    selected
                                      ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                                      : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-hover)]'
                                  }`}
                                >
                                  <div className="min-w-0">
                                    <div className="truncate text-[12.5px] font-medium">
                                      {opt.label}
                                    </div>
                                    {opt.description && (
                                      <div className="truncate text-[11px] text-[var(--ink-faint)]">
                                        {opt.description}
                                      </div>
                                    )}
                                  </div>
                                  {selected && (
                                    <Check className="h-3.5 w-3.5 shrink-0 text-[var(--ink-primary)]" />
                                  )}
                                </button>
                              );
                            })}
                          </div>
                        </div>
                      )}

                      {thinkingOption && thinkingOption.options.length > 0 && (
                        <div
                          className={
                            modelOption && modelOption.options.length > 0
                              ? 'mt-2 border-t border-[var(--border-subtle)] pt-2'
                              : ''
                          }
                        >
                          <div className="mb-1.5 flex items-center justify-between px-2">
                            <span className="text-[11px] font-medium text-[var(--ink-faint)]">
                              思考强度
                            </span>
                            {activeThinkingChoice && (
                              <span className="text-[11px] text-[var(--ink-secondary)]">
                                {activeThinkingChoice.label}
                              </span>
                            )}
                          </div>
                          <div
                            data-testid="thinking-segmented-bar"
                            className="grid gap-1 rounded-xl bg-[var(--bg-surface-subtle)] p-1"
                            style={{
                              gridTemplateColumns: `repeat(${thinkingOption.options.length}, minmax(0, 1fr))`,
                            }}
                          >
                            {thinkingOption.options.map((opt) => {
                              const selected = opt.value === thinkingOption.current_value;
                              return (
                                <button
                                  key={opt.value}
                                  type="button"
                                  aria-pressed={selected}
                                  onClick={() => {
                                    if (activeSessionId) {
                                      void patchActiveSessionConfig({ thinking_level: opt.value });
                                    } else {
                                      setDraftModelConfig({ thinking_level: opt.value });
                                    }
                                  }}
                                  className={`rounded-lg px-2 py-1 text-center text-[12px] font-medium transition ${
                                    selected
                                      ? 'bg-[var(--bg-surface)] text-[var(--ink-primary)] shadow-[var(--shadow-card)]'
                                      : 'text-[var(--ink-muted)] hover:text-[var(--ink-primary)]'
                                  }`}
                                >
                                  {opt.label}
                                </button>
                              );
                            })}
                          </div>
                        </div>
                      )}
                    </div>
                  )}
                </div>
              )}

              {!hasModelOrThinking &&
                !activeSessionId &&
                (recentModelConfig?.model || recentModelConfig?.thinking_level) && (
                  <span
                    data-testid="draft-recent-model-badge"
                    title="新对话将默认使用最近使用的模型与思考强度"
                    className="flex h-8 max-w-[230px] items-center gap-1.5 rounded-xl px-2.5 text-[13px] text-[var(--ink-secondary)]"
                  >
                    {recentModelConfig.model && (
                      <span className="truncate">{recentModelConfig.model}</span>
                    )}
                    {recentModelConfig.thinking_level && (
                      <span className="shrink-0 text-[var(--ink-faint)]">
                        {formatThinkingShortLabel(
                          recentModelConfig.thinking_level,
                          recentModelConfig.thinking_level
                        )}
                      </span>
                    )}
                  </span>
                )}

              {/* Circular Stop / Send Action Button(s) strictly at far bottom-right */}
              {isRunning && !hasDraftInput ? (
                <button
                  type="button"
                  onClick={(e) => void cancelActiveTurn({ restoreToDraft: e.shiftKey })}
                  title="停止生成 (Esc，Shift+点击停止并撤回输入)"
                  aria-label="Stop generation"
                  className="flex h-[34px] w-[34px] shrink-0 items-center justify-center rounded-full bg-[var(--ink-primary)] text-[var(--bg-surface)] transition hover:opacity-90"
                >
                  <Square className="h-3 w-3 fill-current" />
                </button>
              ) : (
                <div className="flex shrink-0 items-center gap-1.5">
                  {isRunning && (
                    <button
                      type="button"
                      onClick={(e) => void cancelActiveTurn({ restoreToDraft: e.shiftKey })}
                      title="停止当前生成 (Esc)"
                      aria-label="Stop generation"
                      className="flex h-[32px] w-[32px] shrink-0 items-center justify-center rounded-full bg-[var(--bg-surface-subtle)] text-[var(--ink-secondary)] transition hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                    >
                      <Square className="h-3 w-3 fill-current" />
                    </button>
                  )}
                  <button
                    type="button"
                    disabled={!canSend}
                    onClick={() => void handleSubmit()}
                    title={
                      isRunning
                        ? '立即插话发送 (Enter)'
                        : activeSessionId
                          ? '发送 (Enter)'
                          : '开始对话并发送 (Enter)'
                    }
                    aria-label="Send prompt"
                    className={`flex h-[34px] w-[34px] shrink-0 items-center justify-center rounded-full transition ${
                      canSend
                        ? 'bg-[var(--ink-primary)] text-[var(--bg-surface)] hover:opacity-90'
                        : 'bg-[#9e9ea4]/65 text-white dark:bg-[#4a4a52]/75 dark:text-[#1a1a1e]'
                    }`}
                  >
                    {isSendingPrompt ? (
                      <Loader2 className="h-4 w-4 animate-spin" />
                    ) : (
                      <ArrowUp className="h-[17px] w-[17px]" strokeWidth={2.25} />
                    )}
                  </button>
                </div>
              )}
            </div>
          </div>
        </div>
      </div>
    </div>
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
    <svg width="15" height="15" viewBox="0 0 18 18" aria-hidden="true">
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
  metrics,
  onCompact,
}: {
  usage: ContextUsage | null;
  metrics: SessionMetrics | null;
  onCompact: () => void;
}) {
  const cap = usage?.context_window_size || EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS;
  const fallbackCache =
    !metrics && usage
      ? calculateCacheStats({
          input_tokens: usage.input_tokens,
          output_tokens: usage.output_tokens,
          cached_read_tokens: usage.cached_read_tokens,
          cached_write_tokens: usage.cached_write_tokens,
          total_tokens: usage.total_tokens,
        })
      : null;

  const cacheHitPercent = metrics
    ? metrics.cache_hit_percent
    : fallbackCache?.cache_hit_percent ?? 0;
  const cachedReadTokens = metrics
    ? metrics.total_cached_read_tokens
    : usage?.cached_read_tokens ?? 0;
  const cachedWriteTokens = metrics
    ? metrics.total_cached_write_tokens
    : usage?.cached_write_tokens ?? 0;
  const uncachedInputTokens = metrics
    ? metrics.total_uncached_input_tokens
    : fallbackCache?.uncached_input_tokens ?? usage?.input_tokens ?? 0;

  const primaryLastTps = metrics
    ? metrics.last_generation_tps > 0
      ? metrics.last_generation_tps
      : metrics.last_tps
    : 0;
  const primaryAvgTps = metrics
    ? metrics.avg_generation_tps > 0
      ? metrics.avg_generation_tps
      : metrics.avg_tps
    : 0;

  return (
    <div
      data-testid="context-popover"
      className="absolute bottom-8 right-0 z-40 w-72 rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-3.5 shadow-[var(--shadow-popover)]"
    >
      {usage && (
        <div>
          <div className="mb-2 flex items-center justify-between">
            <span className="text-[12px] font-semibold text-[var(--ink-primary)]">
              Context Window
            </span>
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
              <span>Output &amp; thinking</span>
              <span className="font-mono text-[var(--ink-secondary)]">
                {formatTokenCount(usage.output_tokens + usage.thought_tokens)}
              </span>
            </div>
          </div>
        </div>
      )}

      {(metrics || (fallbackCache && cachedReadTokens > 0)) && (
        <div
          className={
            usage ? 'mt-3 border-t border-[var(--border-subtle)] pt-2.5' : ''
          }
        >
          <div className="mb-2 flex items-center justify-between">
            <span className="inline-flex items-center gap-1.5 text-[12px] font-semibold text-[var(--ink-primary)]">
              <Zap className="h-3.5 w-3.5 text-[var(--accent)]" />
              Performance &amp; Cache
            </span>
            {metrics && metrics.turn_count > 0 && (
              <span className="font-mono text-[10.5px] text-[var(--ink-faint)]">
                {metrics.turn_count} {metrics.turn_count === 1 ? 'turn' : 'turns'}
              </span>
            )}
          </div>

          {metrics && (primaryLastTps > 0 || primaryAvgTps > 0 || metrics.last_ttft_ms > 0) && (
            <div className="mb-2.5 grid grid-cols-3 gap-1.5 rounded-xl bg-[var(--bg-surface-subtle)] p-2 text-center">
              <div>
                <div className="text-[9.5px] uppercase tracking-wider text-[var(--ink-faint)]">
                  Last TPS
                </div>
                <div className="font-mono text-[11.5px] font-semibold text-[var(--ink-primary)]">
                  {primaryLastTps > 0 ? primaryLastTps.toFixed(1) : '—'}
                </div>
              </div>
              <div>
                <div className="text-[9.5px] uppercase tracking-wider text-[var(--ink-faint)]">
                  Avg TPS
                </div>
                <div className="font-mono text-[11.5px] font-semibold text-[var(--ink-primary)]">
                  {primaryAvgTps > 0 ? primaryAvgTps.toFixed(1) : '—'}
                </div>
              </div>
              <div>
                <div className="text-[9.5px] uppercase tracking-wider text-[var(--ink-faint)]">
                  TTFT
                </div>
                <div className="font-mono text-[11.5px] font-semibold text-[var(--ink-primary)]">
                  {metrics.last_ttft_ms > 0 ? formatDurationMs(metrics.last_ttft_ms) : '—'}
                </div>
              </div>
            </div>
          )}

          <div className="mb-1 flex items-center justify-between text-[11.5px]">
            <span className="text-[var(--ink-muted)]">Cache hit rate</span>
            <span className="font-mono font-medium text-[var(--ok)]">
              {formatPercent1(cacheHitPercent)}
            </span>
          </div>
          <div className="mb-2 h-1.5 w-full overflow-hidden rounded-full bg-[var(--bg-surface-hover)]">
            <div
              className="h-full rounded-full bg-[var(--ok)]"
              style={{ width: `${Math.min(100, Math.max(0, cacheHitPercent))}%` }}
            />
          </div>

          <div className="space-y-1 text-[11px] text-[var(--ink-muted)]">
            <div className="flex justify-between">
              <span>Cached read</span>
              <span className="font-mono text-[var(--ink-secondary)]">
                {formatTokenCount(cachedReadTokens)}
              </span>
            </div>
            <div className="flex justify-between">
              <span>Cached write</span>
              <span className="font-mono text-[var(--ink-secondary)]">
                {formatTokenCount(cachedWriteTokens)}
              </span>
            </div>
            <div className="flex justify-between">
              <span>Uncached input</span>
              <span className="font-mono text-[var(--ink-secondary)]">
                {formatTokenCount(uncachedInputTokens)}
              </span>
            </div>
            {metrics && metrics.total_tokens > 0 && (
              <div className="flex justify-between border-t border-[var(--border-subtle)]/70 pt-1">
                <span>Session total</span>
                <span className="font-mono text-[var(--ink-primary)]">
                  {formatTokenCount(metrics.total_tokens)}
                </span>
              </div>
            )}
          </div>
        </div>
      )}

      {usage && (
        <>
          <p className="mt-2.5 text-[10.5px] text-[var(--ink-faint)]">
            Normalized to Antigravity&apos;s 512K effective compaction limit.
          </p>
          <button
            type="button"
            onClick={onCompact}
            className="mt-2 flex w-full items-center justify-center gap-1.5 rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface-subtle)] py-1.5 text-[12px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
          >
            <Sparkles className="h-3.5 w-3.5 text-[var(--accent)]" />
            <span>Run /compact now</span>
          </button>
        </>
      )}
    </div>
  );
}
