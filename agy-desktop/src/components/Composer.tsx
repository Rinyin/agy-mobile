import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ClipboardEvent,
  type DragEvent,
  type KeyboardEvent,
} from 'react';
import {
  AlertTriangle,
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
  ListPlus,
  Loader2,
  MessageSquarePlus,
  Monitor,
  Paperclip,
  Plus,
  RotateCw,
  Server,
  Shield,
  ShieldCheck,
  Slash,
  Sparkles,
  Square,
  X,
  Zap,
} from 'lucide-react';
import { bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import {
  appendPromptHistory,
  clearComposerDraft,
  composerThreadKey,
  flushComposerDraftSaves,
  isCaretOnFirstLine,
  isCaretOnLastLine,
  loadComposerDraft,
  loadPromptHistory,
  saveComposerDraftImmediate,
  scheduleComposerDraftSave,
  stepPromptHistory,
  withPreEditDraft,
  type EditQueueStash,
  type LocalQueuedPrompt,
  type PromptHistoryNavState,
} from '../lib/composerDraftStore';
import { fuzzyMatch } from '../lib/fuzzy';
import { useImeComposition } from '../lib/ime';
import {
  PROMPT_SNIPPETS_STORAGE_KEY,
  expandPromptSnippet,
  loadPromptSnippets,
  type PromptSnippet,
} from '../lib/promptSnippets';
import { resolveEffectiveWorktreePath } from '../lib/worktreePath';
import {
  HIGH_CONTEXT_USAGE_PERCENT,
  contextUsageFingerprint,
  detectActiveSlashTrigger,
  detectMentionTrigger,
  filterVirtualMentions,
  filterVisibleSlashCommands,
  formatDiffContextBlock,
  formatMentionInsertion,
  isBlockedLogoutPrompt,
  isCompactSlashPrompt,
  refChipLabel,
  splitHighlightRuns,
  triggerDismissKey,
  useMentionFileSearch,
  type VirtualMentionKind,
} from '../lib/mentionSearch';
import {
  PROJECT_FILTER_NONE,
  applyRecentConfigToTemplate,
  findModelConfigOption,
  findThinkingConfigOption,
  getLastDraftSendSessionId,
  gitBranchCacheKey,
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
  MIN_GENERATION_DURATION_MS,
  calculateCacheStats,
  formatBytes,
  formatDurationMs,
  formatPercent1,
  formatTokenCount,
  formatTps,
} from '../utils/format';
import { MarkdownBlock } from './MarkdownBlock';
import { QueuedRunsTray, type TrayQueueItem } from './QueuedRunsTray';
import { WorkspaceTargetPicker } from './WorkspaceTargetPicker';

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_COMMANDS: SlashCommandItem[] = [];
const EMPTY_QUEUED: QueuedPromptItem[] = [];
const EMPTY_LOCAL_QUEUED: LocalQueuedPrompt[] = [];
const DOUBLE_ESC_WINDOW_MS = 1500;
const INITIAL_HISTORY_NAV: PromptHistoryNavState = { cursor: -1, stashedDraft: null };

function formatModeLabel(modeId: string, fallbackName: string): string {
  const low = modeId.toLowerCase();
  if (low === 'bypass' || low === 'allow-all' || low === 'auto_approve_all') return '完全访问';
  if (low === 'default') return '默认';
  if (low === 'auto' || low === 'auto_edit' || low === 'auto-edit') return '自动';
  if (low === 'edit' || low === 'edit_only' || low === 'edit-only') return '仅编辑';
  if (low === 'plan' || low === 'read_only' || low === 'read-only') return '计划';
  return fallbackName || modeId;
}

/** Thinking intensity levels are displayed verbatim as returned by `agy acp` configOptions. */
function formatThinkingShortLabel(value: string, label: string): string {
  return (label || value).trim();
}

export function Composer() {
  const demoMode = useAppStore((s) => s.demoMode);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftMode = useAppStore((s) => s.draftMode);
  const draftAutoApproveAll = useAppStore((s) => s.draftAutoApproveAll);
  const draftSandbox = useAppStore((s) => s.draftSandbox);
  const draftWorktreePath = useAppStore((s) => s.draftWorktreePath);
  const draftAdditionalDirs = useAppStore((s) => s.draftAdditionalDirs);
  const gitStatus = useAppStore((s) => s.gitStatus);
  const gitBranchesByProject = useAppStore((s) => s.gitBranchesByProject);
  const composerFocusNonce = useAppStore((s) => s.composerFocusNonce);
  const composerDraftText = useAppStore((s) => s.composerDraftText);
  const composerDraftNonce = useAppStore((s) => s.composerDraftNonce);
  const pendingComposerInsert = useAppStore((s) => s.pendingComposerInsert);
  const stagedAttachments = useAppStore((s) => s.stagedAttachments);
  const isSendingPrompt = useAppStore((s) => s.isSendingPrompt);
  const btwCard = useAppStore((s) => s.btwCard);

  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const threadKey = composerThreadKey(activeServerId, activeSessionId);
  const config = useAppStore((s) => (key ? s.configBySession[key] : undefined)) ?? null;
  const configTemplate =
    useAppStore((s) => s.configTemplateByServer[s.activeServerId]) ?? null;
  const recentModelConfig = useAppStore(
    (s) => s.lastModelConfigByServer[s.activeServerId]
  );
  const sessionCommands = useAppStore((s) => (key ? s.commandsBySession[key] : undefined));
  const templateCommands = useAppStore((s) => s.commandsTemplateByServer[s.activeServerId]);
  const liveCommands =
    sessionCommands && sessionCommands.length > 0
      ? sessionCommands
      : templateCommands && templateCommands.length > 0
        ? templateCommands
        : EMPTY_COMMANDS;
  const contextUsage = useAppStore((s) => (key ? s.contextUsageBySession[key] : undefined)) ?? null;
  const sessionMetrics = useAppStore((s) => (key ? s.metricsBySession[key] : undefined)) ?? null;
  const queuedPrompts = useAppStore((s) => (key ? s.queuedPromptsBySession[key] : undefined)) ?? EMPTY_QUEUED;
  const localQueuedPrompts =
    useAppStore((s) => (key ? s.localQueuedPromptsBySession[key] : undefined)) ?? EMPTY_LOCAL_QUEUED;
  const isQueueParked = useAppStore((s) => (key ? Boolean(s.parkedQueueBySession[key]) : false));
  const securityWarning =
    useAppStore((s) => (key ? s.securityWarningBySession[key] : undefined)) ?? null;
  const isParked = useAppStore((s) => (key ? Boolean(s.parkedBySession[key]) : false));

  const setDraftSandbox = useAppStore((s) => s.setDraftSandbox);
  const setDraftMode = useAppStore((s) => s.setDraftMode);
  const setDraftModelConfig = useAppStore((s) => s.setDraftModelConfig);
  const addDraftAdditionalDir = useAppStore((s) => s.addDraftAdditionalDir);
  const removeDraftAdditionalDir = useAppStore((s) => s.removeDraftAdditionalDir);
  const stageFiles = useAppStore((s) => s.stageFiles);
  const removeStagedAttachment = useAppStore((s) => s.removeStagedAttachment);
  const sendPrompt = useAppStore((s) => s.sendPrompt);
  const cancelActiveTurn = useAppStore((s) => s.cancelActiveTurn);
  const cancelQueuedPrompt = useAppStore((s) => s.cancelQueuedPrompt);
  const enqueueLocalPrompt = useAppStore((s) => s.enqueueLocalPrompt);
  const updateLocalQueuedPrompt = useAppStore((s) => s.updateLocalQueuedPrompt);
  const reorderLocalQueuedPrompts = useAppStore((s) => s.reorderLocalQueuedPrompts);
  const removeLocalQueuedPrompt = useAppStore((s) => s.removeLocalQueuedPrompt);
  const clearQueuedPrompts = useAppStore((s) => s.clearQueuedPrompts);
  const resumeQueuedPrompts = useAppStore((s) => s.resumeQueuedPrompts);
  const promoteQueuedRun = useAppStore((s) => s.promoteQueuedRun);
  const editQueuedPrompt = useAppStore((s) => s.editQueuedPrompt);
  const dismissSessionSecurityWarning = useAppStore((s) => s.dismissSessionSecurityWarning);
  const patchActiveSessionConfig = useAppStore((s) => s.patchActiveSessionConfig);
  const searchWorkspaceFiles = useAppStore((s) => s.searchWorkspaceFiles);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);
  const dismissBtwCard = useAppStore((s) => s.dismissBtwCard);
  const retryBtwCard = useAppStore((s) => s.retryBtwCard);
  const sendBtwToMain = useAppStore((s) => s.sendBtwToMain);
  const pushToast = useAppStore((s) => s.pushToast);

  const activeBtwCard =
    btwCard &&
    (btwCard.serverId ?? activeServerId) === activeServerId &&
    btwCard.sessionId === (activeSessionId ?? '')
      ? btwCard
      : null;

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
  }, [activeSession?.project_id, projects]);
  const draftProject = useMemo(() => {
    if (!draftProjectId || draftProjectId === PROJECT_FILTER_NONE) return null;
    return projects.find((p) => p.id === draftProjectId) ?? null;
  }, [draftProjectId, projects]);

  const [text, setText] = useState(() => loadComposerDraft(threadKey)?.text ?? '');
  const [cursorPos, setCursorPos] = useState(() => (loadComposerDraft(threadKey)?.text ?? '').length);
  const [selectedAcIndex, setSelectedAcIndex] = useState(0);
  const [dismissedTrigger, setDismissedTrigger] = useState<string | null>(null);
  const [isDraggingOver, setIsDraggingOver] = useState(false);
  const [editQueueStash, setEditQueueStash] = useState<EditQueueStash | null>(null);
  const [promotingQueueId, setPromotingQueueId] = useState<string | null>(null);
  const [loadingVirtualMention, setLoadingVirtualMention] = useState<VirtualMentionKind | null>(null);
  const [compactStaleByKey, setCompactStaleByKey] = useState<Record<string, string>>({});
  const [escArmed, setEscArmed] = useState(false);

  // Custom rounded popovers (zero native <select>!)
  const [plusMenuOpen, setPlusMenuOpen] = useState(false);
  const [modeMenuOpen, setModeMenuOpen] = useState(false);
  const [confirmBypassInMenu, setConfirmBypassInMenu] = useState(false);
  const [savedSnippets, setSavedSnippets] = useState<PromptSnippet[]>(() => loadPromptSnippets());
  const [modelMenuOpen, setModelMenuOpen] = useState(false);
  const [contextPopoverOpen, setContextPopoverOpen] = useState(false);
  const [extraDirInput, setExtraDirInput] = useState('');
  const [btwCopied, setBtwCopied] = useState(false);

  const composerIme = useImeComposition();
  const extraDirIme = useImeComposition();

  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const fileInputRef = useRef<HTMLInputElement>(null);
  const plusRef = useRef<HTMLDivElement>(null);
  const modeRef = useRef<HTMLDivElement>(null);
  const cancelBypassBtnRef = useRef<HTMLButtonElement>(null);
  const modelRef = useRef<HTMLDivElement>(null);
  const contextRef = useRef<HTMLDivElement>(null);
  const acOptionRefs = useRef<(HTMLButtonElement | null)[]>([]);
  const dragDepthRef = useRef(0);
  const escArmTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const pendingMentionPickRef = useRef<string | null>(null);
  const lastInsertNonceRef = useRef(0);
  const historyNavRef = useRef<PromptHistoryNavState>(INITIAL_HISTORY_NAV);
  const prevThreadKeyRef = useRef(threadKey);
  const skipNextDraftScheduleRef = useRef(true);
  const editStashRef = useRef<EditQueueStash | null>(editQueueStash);
  editStashRef.current = editQueueStash;
  const liveDraftRef = useRef({ text, draftMode, draftAutoApproveAll, threadKey });
  liveDraftRef.current = { text, draftMode, draftAutoApproveAll, threadKey };

  const disarmEsc = useCallback(() => {
    if (escArmTimerRef.current !== null) {
      clearTimeout(escArmTimerRef.current);
      escArmTimerRef.current = null;
    }
    setEscArmed(false);
  }, []);

  const armEsc = useCallback(() => {
    if (escArmTimerRef.current !== null) clearTimeout(escArmTimerRef.current);
    setEscArmed(true);
    escArmTimerRef.current = setTimeout(() => {
      escArmTimerRef.current = null;
      setEscArmed(false);
    }, DOUBLE_ESC_WINDOW_MS);
  }, []);

  const isRunning =
    !isParked &&
    !activeSession?.parked_waiting_subagents &&
    (activeSession?.status === 'running' || activeSession?.status === 'waiting_permission');

  const trayItems = useMemo<TrayQueueItem[]>(() => {
    const seen = new Set<string>();
    const out: TrayQueueItem[] = [];
    for (const item of queuedPrompts) {
      if (seen.has(item.queue_id)) continue;
      seen.add(item.queue_id);
      out.push({ ...item, isLocal: false });
    }
    for (const item of localQueuedPrompts) {
      if (seen.has(item.queue_id)) continue;
      seen.add(item.queue_id);
      out.push({ ...item, isLocal: true });
    }
    return out;
  }, [queuedPrompts, localQueuedPrompts]);

  // Restore saved draft execution mode when landing directly on an unsaved draft canvas
  useEffect(() => {
    if (activeSessionId) return;
    const stored = loadComposerDraft(threadKey);
    if (stored && (stored.mode || stored.autoApproveAll)) {
      setDraftMode(stored.mode ?? null, Boolean(stored.autoApproveAll));
    }
    // Only on initial mount; thread switches are handled below.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // Flush pending draft writes and timers cleanly on unmount
  useEffect(
    () => () => {
      flushComposerDraftSaves();
      if (escArmTimerRef.current !== null) clearTimeout(escArmTimerRef.current);
    },
    []
  );

  useEffect(() => {
    if (!isRunning) disarmEsc();
  }, [isRunning, disarmEsc]);

  // Isolate and persist drafts per server + session/draft key (zero cross-thread bleed)
  useEffect(() => {
    setPlusMenuOpen(false);
    setModeMenuOpen(false);
    setModelMenuOpen(false);
    setContextPopoverOpen(false);

    const prevKey = prevThreadKeyRef.current;
    if (prevKey === threadKey) return;
    prevThreadKeyRef.current = threadKey;

    const activeStash = editStashRef.current;
    const prevDraftText =
      activeStash && activeStash.threadKey === prevKey
        ? withPreEditDraft(liveDraftRef.current.text, activeStash.preEditDraft)
        : liveDraftRef.current.text;
    const prevWasUnsavedDraft = prevKey.endsWith('::__draft__');
    saveComposerDraftImmediate(
      prevKey,
      prevWasUnsavedDraft
        ? {
            text: prevDraftText,
            mode: liveDraftRef.current.draftMode,
            autoApproveAll: liveDraftRef.current.draftAutoApproveAll,
          }
        : { text: prevDraftText }
    );

    if (activeStash) {
      setEditQueueStash(null);
    }
    historyNavRef.current = INITIAL_HISTORY_NAV;
    pendingMentionPickRef.current = null;
    setDismissedTrigger(null);
    disarmEsc();

    const nextStored = loadComposerDraft(threadKey);
    const nextText = nextStored?.text ?? '';
    skipNextDraftScheduleRef.current = true;
    liveDraftRef.current.text = nextText;
    setText(nextText);
    setCursorPos(nextText.length);
    if (!activeSessionId) {
      setDraftMode(nextStored?.mode ?? null, Boolean(nextStored?.autoApproveAll));
    }
  }, [threadKey, activeSessionId, setDraftMode, disarmEsc]);

  // Debounced persistence of the active thread's unsent draft
  useEffect(() => {
    if (editQueueStash) return;
    if (skipNextDraftScheduleRef.current) {
      skipNextDraftScheduleRef.current = false;
      return;
    }
    scheduleComposerDraftSave(
      threadKey,
      activeSessionId
        ? { text }
        : { text, mode: draftMode, autoApproveAll: draftAutoApproveAll }
    );
  }, [text, draftMode, draftAutoApproveAll, threadKey, activeSessionId, editQueueStash]);

  // Hermes `withPreEditDraft` guard: recover both edited text and stashed draft if the row vanishes mid-edit
  useEffect(() => {
    if (!editQueueStash || editQueueStash.threadKey !== threadKey) return;
    if (localQueuedPrompts.some((q) => q.queue_id === editQueueStash.queueId)) return;
    const merged = withPreEditDraft(liveDraftRef.current.text, editQueueStash.preEditDraft);
    setEditQueueStash(null);
    liveDraftRef.current.text = merged;
    setText(merged);
    setCursorPos(merged.length);
    pushToast({
      kind: 'warning',
      title: '排队消息已发送或移除',
      detail: '已保留编辑内容并与原草稿合并。',
    });
  }, [editQueueStash, localQueuedPrompts, threadKey, pushToast]);

  // Auto-focus composer when user triggers "+ New" / Ctrl+N / Ctrl+L
  useEffect(() => {
    if (composerFocusNonce > 0) {
      textareaRef.current?.focus();
    }
  }, [composerFocusNonce]);

  // Restore text from Rewind / Cancel-to-Draft / editQueuedPrompt
  useEffect(() => {
    if (composerDraftNonce > 0) {
      historyNavRef.current = INITIAL_HISTORY_NAV;
      liveDraftRef.current.text = composerDraftText;
      setText(composerDraftText);
      const pos = composerDraftText.length;
      setCursorPos(pos);
      saveComposerDraftImmediate(
        liveDraftRef.current.threadKey,
        activeSessionId
          ? { text: composerDraftText }
          : {
              text: composerDraftText,
              mode: liveDraftRef.current.draftMode,
              autoApproveAll: liveDraftRef.current.draftAutoApproveAll,
            }
      );
      requestAnimationFrame(() => {
        textareaRef.current?.focus();
        textareaRef.current?.setSelectionRange(pos, pos);
      });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [composerDraftNonce, composerDraftText]);

  // Splice inline references (e.g. `@path:L42-L50` from DiffInspector) at current caret without discarding draft
  useEffect(() => {
    if (!pendingComposerInsert || pendingComposerInsert.nonce <= lastInsertNonceRef.current) return;
    lastInsertNonceRef.current = pendingComposerInsert.nonce;
    const raw = pendingComposerInsert.text;
    const el = textareaRef.current;
    const current = liveDraftRef.current.text;
    const start = el?.selectionStart ?? current.length;
    const end = el?.selectionEnd ?? start;
    const before = current.slice(0, start);
    const after = current.slice(end);
    const needsLeadSpace = before.length > 0 && !/\s$/.test(before) && !/^\s/.test(raw);
    const needsTrailSpace = !/\s$/.test(raw) && (after.length === 0 || !/^\s/.test(after));
    const inserted = `${needsLeadSpace ? ' ' : ''}${raw}${needsTrailSpace ? ' ' : ''}`;
    const next = `${before}${inserted}${after}`;
    const nextPos = before.length + inserted.length;
    historyNavRef.current = INITIAL_HISTORY_NAV;
    liveDraftRef.current.text = next;
    setText(next);
    setCursorPos(nextPos);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(nextPos, nextPos);
    });
  }, [pendingComposerInsert]);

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

  const rawSlashTrigger = useMemo(() => detectActiveSlashTrigger(text, cursorPos), [text, cursorPos]);
  const rawMentionTrigger = useMemo(
    () => (rawSlashTrigger ? null : detectMentionTrigger(text, cursorPos)),
    [rawSlashTrigger, text, cursorPos]
  );
  const rawTriggerKey = rawSlashTrigger
    ? triggerDismissKey('slash', rawSlashTrigger.startIndex, rawSlashTrigger.query)
    : rawMentionTrigger
      ? triggerDismissKey('mention', rawMentionTrigger.startIndex, rawMentionTrigger.query)
      : null;

  useEffect(() => {
    if (dismissedTrigger !== null && rawTriggerKey !== dismissedTrigger) {
      setDismissedTrigger(null);
    }
  }, [dismissedTrigger, rawTriggerKey]);

  const slashTrigger =
    rawSlashTrigger && rawTriggerKey !== dismissedTrigger ? rawSlashTrigger : null;
  const mentionTrigger =
    rawMentionTrigger && rawTriggerKey !== dismissedTrigger ? rawMentionTrigger : null;

  const hasSearchableWorkspace = Boolean(
    activeSession?.project_id || draftProject || projects.length > 0
  );
  const mentionScopeKey = `${activeServerId}::${activeSession?.project_id || draftProject?.id || projects[0]?.id || ''}`;
  const mentionSearch = useMentionFileSearch({
    active: Boolean(mentionTrigger && hasSearchableWorkspace),
    query: mentionTrigger?.query ?? '',
    scopeKey: mentionScopeKey,
    searchFiles: searchWorkspaceFiles,
  });

  const isSlashTriggerActive = Boolean(slashTrigger);
  useEffect(() => {
    if (isSlashTriggerActive) {
      setSavedSnippets(loadPromptSnippets());
    }
  }, [isSlashTriggerActive]);

  useEffect(() => {
    const onStorage = (ev: StorageEvent) => {
      if (ev.key === null || ev.key === PROMPT_SNIPPETS_STORAGE_KEY) {
        setSavedSnippets(loadPromptSnippets());
      }
    };
    window.addEventListener('storage', onStorage);
    return () => window.removeEventListener('storage', onStorage);
  }, []);

  useEffect(() => {
    if (!modeMenuOpen) {
      setConfirmBypassInMenu(false);
    }
  }, [modeMenuOpen]);

  useEffect(() => {
    if (confirmBypassInMenu) {
      cancelBypassBtnRef.current?.focus();
    }
  }, [confirmBypassInMenu]);

  const slashMatches = useMemo(() => {
    if (!slashTrigger) return [];
    const visible = filterVisibleSlashCommands(liveCommands, slashTrigger.query);
    return activeSessionId ? visible : visible.filter((cmd) => cmd.name.toLowerCase() !== 'btw');
  }, [slashTrigger, liveCommands, activeSessionId]);
  const liveCommandNames = useMemo(
    () => new Set(liveCommands.map((c) => c.name.trim().toLowerCase())),
    [liveCommands]
  );
  const snippetMatches = useMemo<PromptSnippet[]>(() => {
    if (!slashTrigger) return [];
    const q = slashTrigger.query.trim();
    const eligible = savedSnippets.filter((snip) => {
      const trig = snip.trigger.toLowerCase();
      return trig !== 'logout' && !liveCommandNames.has(trig);
    });
    if (!q) return eligible;
    return eligible
      .map((snip) => {
        const triggerHit = fuzzyMatch(q, snip.trigger);
        const titleHit = fuzzyMatch(q, snip.title);
        const score = Math.max(
          triggerHit ? triggerHit.score + 50 : -Infinity,
          titleHit ? titleHit.score : -Infinity
        );
        return { snip, score };
      })
      .filter((entry) => Number.isFinite(entry.score))
      .sort((a, b) => b.score - a.score)
      .map((entry) => entry.snip);
  }, [slashTrigger, savedSnippets, liveCommandNames]);
  const currentUsageFp = contextUsageFingerprint(contextUsage);
  useEffect(() => {
    if (!key || !currentUsageFp) return;
    setCompactStaleByKey((prev) => {
      if (!(key in prev) || prev[key] === currentUsageFp) return prev;
      const next = { ...prev };
      delete next[key];
      return next;
    });
  }, [key, currentUsageFp]);

  const isContextUsageStale = Boolean(
    key && currentUsageFp && compactStaleByKey[key] === currentUsageFp
  );
  const showHighContextCompactPill = Boolean(
    activeSessionId &&
      contextUsage &&
      contextUsage.usage_percent >= HIGH_CONTEXT_USAGE_PERCENT &&
      !isContextUsageStale
  );

  const markCompactTriggered = useCallback(() => {
    if (!key || !currentUsageFp) return;
    setCompactStaleByKey((prev) =>
      prev[key] === currentUsageFp ? prev : { ...prev, [key]: currentUsageFp }
    );
  }, [key, currentUsageFp]);

  const triggerCompact = useCallback(() => {
    setContextPopoverOpen(false);
    markCompactTriggered();
    void sendPrompt('/compact', 'auto');
  }, [markCompactTriggered, sendPrompt]);

  const totalSlashEntries = slashMatches.length + snippetMatches.length;
  const mentionProject = activeProject ?? draftProject;
  const virtualMentions = useMemo(
    () =>
      mentionTrigger && mentionProject && (activeServer || demoMode)
        ? filterVirtualMentions(mentionTrigger.query)
        : [],
    [mentionTrigger, mentionProject, activeServer, demoMode]
  );
  const mentionMatches = mentionSearch.items;
  const showMentionPopover = Boolean(
    mentionTrigger &&
      (virtualMentions.length > 0 ||
        (hasSearchableWorkspace &&
          (mentionMatches.length > 0 ||
            mentionSearch.isSearching ||
            mentionSearch.error ||
            (mentionTrigger.query.trim().length > 0 && !mentionSearch.isStale))))
  );
  const showEmptySlashHint = Boolean(
    slashTrigger && slashTrigger.query === '' && totalSlashEntries === 0
  );
  const showSlashPopover = Boolean(slashTrigger && (totalSlashEntries > 0 || showEmptySlashHint));
  const isAutocompleteOpen = showSlashPopover || showMentionPopover;

  const activeListCount = showSlashPopover
    ? totalSlashEntries
    : showMentionPopover
      ? virtualMentions.length + (mentionSearch.isStale ? 0 : mentionMatches.length)
      : 0;

  useEffect(() => {
    setSelectedAcIndex(0);
  }, [slashTrigger?.query, mentionTrigger?.query, mentionMatches.length]);

  useEffect(() => {
    if (activeListCount <= 0) return;
    acOptionRefs.current[selectedAcIndex]?.scrollIntoView({ block: 'nearest' });
  }, [selectedAcIndex, activeListCount]);

  const replaceDraftText = useCallback((next: string, nextPos = next.length) => {
    historyNavRef.current = INITIAL_HISTORY_NAV;
    setDismissedTrigger(null);
    liveDraftRef.current.text = next;
    setText(next);
    setCursorPos(nextPos);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(nextPos, nextPos);
    });
  }, []);

  const applySlashCompletion = (name: string) => {
    if (!slashTrigger) return;
    const next = `/${name} ${text.slice(slashTrigger.endIndex).trimStart()}`;
    replaceDraftText(next, name.length + 2);
  };

  const applySnippetCompletion = (snippet: PromptSnippet) => {
    if (!slashTrigger) return;
    const targetProject = activeProject ?? draftProject;
    const effectiveWorktree = resolveEffectiveWorktreePath({
      session: activeSession,
      projectRoot: targetProject?.path,
      draftWorktreePath,
    });
    const cwd = effectiveWorktree || activeSession?.cwd || targetProject?.path || '';
    const branchKey = targetProject
      ? gitBranchCacheKey(activeServerId, targetProject.id, effectiveWorktree)
      : '';
    const branch =
      (branchKey ? gitBranchesByProject[branchKey]?.current : undefined) ||
      gitStatus?.branch ||
      targetProject?.git_branch ||
      '';
    const expanded = expandPromptSnippet(snippet.body, {
      branch,
      project: targetProject?.name ?? '',
      cwd,
    });
    const trailing = text.slice(slashTrigger.endIndex).trimStart();
    const next = trailing ? `${expanded} ${trailing}` : expanded;
    historyNavRef.current = INITIAL_HISTORY_NAV;
    setDismissedTrigger(null);
    liveDraftRef.current.text = next;
    setText(next);
    const nextPos = expanded.length;
    setCursorPos(nextPos);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(nextPos, nextPos);
    });
  };

  const applyMentionCompletion = useCallback(
    (path: string) => {
      if (!mentionTrigger) return;
      const before = text.slice(0, mentionTrigger.startIndex);
      const after = text.slice(mentionTrigger.endIndex);
      const inserted = formatMentionInsertion(path);
      const next = `${before}${inserted}${after}`;
      historyNavRef.current = INITIAL_HISTORY_NAV;
      pendingMentionPickRef.current = null;
      setDismissedTrigger(null);
      liveDraftRef.current.text = next;
      setText(next);
      const nextPos = before.length + inserted.length;
      setCursorPos(nextPos);
      requestAnimationFrame(() => {
        textareaRef.current?.focus();
        textareaRef.current?.setSelectionRange(nextPos, nextPos);
      });
    },
    [mentionTrigger, text]
  );

  const applyVirtualMention = useCallback(
    async (kind: VirtualMentionKind) => {
      if (!mentionTrigger || !mentionProject || loadingVirtualMention) return;
      const trigger = mentionTrigger;
      const capturedThreadKey = liveDraftRef.current.threadKey;
      const dismissKey = triggerDismissKey('mention', trigger.startIndex, trigger.query);
      pendingMentionPickRef.current = null;

      if (demoMode || !activeServer) {
        setDismissedTrigger(dismissKey);
        pushToast({
          kind: 'info',
          title: kind === 'staged' ? '暂存区暂无变更' : '工作区暂无未暂存变更',
        });
        return;
      }

      setLoadingVirtualMention(kind);
      try {
        const effectiveWorktree = resolveEffectiveWorktreePath({
          session: activeSession,
          projectRoot: mentionProject.path,
          draftWorktreePath,
        });
        const res = await bridgeClient.getGitDiff(
          {
            id: activeServer.id,
            baseUrl: activeServer.baseUrl,
            token: activeServer.token,
            bypassProxy: activeServer.bypassProxy,
          },
          mentionProject.id,
          { staged: kind === 'staged', worktreePath: effectiveWorktree }
        );
        if (liveDraftRef.current.threadKey !== capturedThreadKey) return;
        const formatted = formatDiffContextBlock(kind, res.diff, {
          bridgeTruncated: res.truncated,
        });
        if (!formatted) {
          setDismissedTrigger(dismissKey);
          pushToast({
            kind: 'info',
            title: kind === 'staged' ? '暂存区暂无变更' : '工作区暂无未暂存变更',
          });
          return;
        }
        const currentText = liveDraftRef.current.text;
        const canSplice =
          trigger.startIndex <= currentText.length &&
          currentText.slice(trigger.startIndex, trigger.startIndex + 1) === '@';
        const before = canSplice ? currentText.slice(0, trigger.startIndex) : currentText;
        const after = canSplice ? currentText.slice(trigger.endIndex) : '';
        const prefix = before.length > 0 && !before.endsWith('\n') ? `${before}\n` : before;
        const next = `${prefix}${formatted.block}${after.replace(/^\n/, '')}`;
        const nextPos = prefix.length + formatted.block.length;
        historyNavRef.current = INITIAL_HISTORY_NAV;
        setDismissedTrigger(null);
        liveDraftRef.current.text = next;
        setText(next);
        setCursorPos(nextPos);
        if (formatted.truncated) {
          pushToast({
            kind: 'info',
            title: `已插入 @${kind}（已截断）`,
            detail:
              formatted.omittedChars > 0
                ? `已省略超出上限的 ${formatted.omittedChars} 个字符`
                : '服务端已按大小上限截断输出',
          });
        }
        requestAnimationFrame(() => {
          textareaRef.current?.focus();
          textareaRef.current?.setSelectionRange(nextPos, nextPos);
        });
      } catch (err) {
        pushToast({
          kind: 'error',
          title: `获取 @${kind} 失败`,
          detail: (err as Error).message,
        });
      } finally {
        setLoadingVirtualMention((prev) => (prev === kind ? null : prev));
      }
    },
    [
      activeServer,
      activeSession,
      demoMode,
      draftWorktreePath,
      loadingVirtualMention,
      mentionProject,
      mentionTrigger,
      pushToast,
    ]
  );

  // Fulfill deferred Enter/Tab pick only after results for the exact typed query have settled
  useEffect(() => {
    const pendingQuery = pendingMentionPickRef.current;
    if (pendingQuery === null) return;
    if (!mentionTrigger || mentionTrigger.query !== pendingQuery) {
      pendingMentionPickRef.current = null;
      return;
    }
    if (mentionSearch.isStale) return;
    pendingMentionPickRef.current = null;
    if (mentionSearch.items[0]) {
      applyMentionCompletion(mentionSearch.items[0].path);
    }
  }, [mentionTrigger, mentionSearch.isStale, mentionSearch.items, applyMentionCompletion]);

  const startEditingQueueItem = (item: TrayQueueItem) => {
    if (!item.isLocal) {
      void editQueuedPrompt(item.queue_id, text);
      return;
    }
    const baseDraft = editQueueStash ? editQueueStash.preEditDraft : text;
    const baseCursor = editQueueStash ? editQueueStash.preEditCursor : cursorPos;
    setEditQueueStash({
      queueId: item.queue_id,
      threadKey,
      originalText: item.text,
      preEditDraft: baseDraft,
      preEditCursor: baseCursor,
    });
    historyNavRef.current = INITIAL_HISTORY_NAV;
    liveDraftRef.current.text = item.text;
    setText(item.text);
    setCursorPos(item.text.length);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(item.text.length, item.text.length);
    });
  };

  const cancelEditingQueueItem = () => {
    if (!editQueueStash) return;
    const { preEditDraft, preEditCursor } = editQueueStash;
    setEditQueueStash(null);
    historyNavRef.current = INITIAL_HISTORY_NAV;
    liveDraftRef.current.text = preEditDraft;
    setText(preEditDraft);
    const clamped = Math.min(preEditDraft.length, Math.max(0, preEditCursor));
    setCursorPos(clamped);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(clamped, clamped);
    });
  };

  const saveEditingQueueItem = () => {
    if (!editQueueStash) return;
    const clean = text.trim();
    if (!clean) {
      pushToast({ kind: 'info', title: '排队消息不能为空', detail: '如需移除请点击右侧关闭按钮。' });
      return;
    }
    if (isBlockedLogoutPrompt(clean)) {
      pushToast({
        kind: 'warning',
        title: '不支持在远程对话中执行 /logout',
        detail: '请在本机终端运行 agy acp --login 管理登录状态。',
      });
      return;
    }
    const updated = updateLocalQueuedPrompt(editQueueStash.queueId, clean);
    const { preEditDraft, preEditCursor } = editQueueStash;
    setEditQueueStash(null);
    const nextText = updated ? preEditDraft : withPreEditDraft(clean, preEditDraft);
    if (!updated) {
      pushToast({
        kind: 'warning',
        title: '排队消息已发送或移除',
        detail: '已保留编辑内容并与原草稿合并。',
      });
    }
    historyNavRef.current = INITIAL_HISTORY_NAV;
    liveDraftRef.current.text = nextText;
    setText(nextText);
    const nextPos = updated ? Math.min(nextText.length, Math.max(0, preEditCursor)) : nextText.length;
    setCursorPos(nextPos);
    requestAnimationFrame(() => {
      textareaRef.current?.focus();
      textareaRef.current?.setSelectionRange(nextPos, nextPos);
    });
  };

  const handlePromoteQueued = async (queueId: string) => {
    if (promotingQueueId !== null) return;
    setPromotingQueueId(queueId);
    try {
      await promoteQueuedRun(queueId);
    } finally {
      setPromotingQueueId(null);
    }
  };

  const handleQueueCurrentDraft = () => {
    const trimmed = text.trim();
    if (!trimmed || !activeSessionId) return;
    if (isBlockedLogoutPrompt(trimmed)) {
      pushToast({
        kind: 'warning',
        title: '不支持在远程对话中执行 /logout',
        detail: '请在本机终端运行 agy acp --login 管理登录状态。',
      });
      return;
    }
    const added = enqueueLocalPrompt(trimmed);
    if (!added) return;
    appendPromptHistory(threadKey, trimmed);
    historyNavRef.current = INITIAL_HISTORY_NAV;
    setDismissedTrigger(null);
    liveDraftRef.current.text = '';
    setText('');
    setCursorPos(0);
    clearComposerDraft(threadKey);
  };

  const handleSubmit = async () => {
    if (editQueueStash) {
      saveEditingQueueItem();
      return;
    }
    const trimmed = text.trim();
    if (isBlockedLogoutPrompt(trimmed)) {
      pushToast({
        kind: 'warning',
        title: '不支持在远程对话中执行 /logout',
        detail: '请在本机终端运行 agy acp --login 管理登录状态。',
      });
      return;
    }
    const isBtw = /^\/btw(?:\s|$)/i.test(trimmed);
    if (isSendingPrompt && !isBtw) return;
    if (isCompactSlashPrompt(trimmed)) {
      markCompactTriggered();
    }
    const hasReadyAttachment = stagedAttachments.some(
      (a) => a.uploadState === 'uploaded' || (!activeSessionId && a.uploadState === 'staged')
    );
    if (!trimmed && !hasReadyAttachment) return;
    const toSend = text;
    const submitServerId = activeServerId;
    const submitSessionId = activeSessionId;
    const submitThreadKey = threadKey;
    const submitDraftMode = draftMode;
    const submitDraftAutoApproveAll = draftAutoApproveAll;
    const prevSessionIds = !submitSessionId
      ? new Set(
          (useAppStore.getState().sessionsByServer[submitServerId] ?? []).map((s) => s.session_id)
        )
      : null;
    if (isBtw) {
      const ok = await sendPrompt(toSend, 'auto');
      if (ok) {
        historyNavRef.current = INITIAL_HISTORY_NAV;
        setDismissedTrigger(null);
        disarmEsc();
        if (
          liveDraftRef.current.threadKey === submitThreadKey &&
          liveDraftRef.current.text === toSend
        ) {
          liveDraftRef.current.text = '';
          setText('');
          setCursorPos(0);
          clearComposerDraft(submitThreadKey);
        }
        if (trimmed) {
          appendPromptHistory(submitThreadKey, trimmed);
        }
      }
      return;
    }
    historyNavRef.current = INITIAL_HISTORY_NAV;
    setDismissedTrigger(null);
    disarmEsc();
    liveDraftRef.current.text = '';
    setText('');
    setCursorPos(0);
    clearComposerDraft(submitThreadKey);
    // Keep default mode: 'auto' (immediate ACP steering during active turns; Alt+Enter queues safely).
    const ok = await sendPrompt(toSend, 'auto');
    if (ok) {
      if (trimmed) {
        appendPromptHistory(submitThreadKey, trimmed);
      }
      return;
    }
    const lastCreatedSid = !submitSessionId ? getLastDraftSendSessionId(submitServerId) : null;
    const createdSessionId =
      lastCreatedSid && prevSessionIds && !prevSessionIds.has(lastCreatedSid)
        ? lastCreatedSid
        : null;
    const restoreThreadKey = createdSessionId
      ? composerThreadKey(submitServerId, createdSessionId)
      : submitThreadKey;
    const restoreIsUnsavedDraft = restoreThreadKey.endsWith('::__draft__');
    if (liveDraftRef.current.threadKey === restoreThreadKey) {
      if (!liveDraftRef.current.text) {
        liveDraftRef.current.text = toSend;
        setText(toSend);
        setCursorPos(toSend.length);
        requestAnimationFrame(() => {
          textareaRef.current?.setSelectionRange(toSend.length, toSend.length);
        });
      }
      saveComposerDraftImmediate(
        restoreThreadKey,
        restoreIsUnsavedDraft
          ? {
              text: liveDraftRef.current.text || toSend,
              mode: submitDraftMode,
              autoApproveAll: submitDraftAutoApproveAll,
            }
          : { text: liveDraftRef.current.text || toSend }
      );
    } else {
      const existingStored = loadComposerDraft(restoreThreadKey);
      const otherExisting = existingStored?.text ?? '';
      saveComposerDraftImmediate(
        restoreThreadKey,
        restoreIsUnsavedDraft
          ? {
              text: otherExisting || toSend,
              mode: existingStored?.mode ?? submitDraftMode,
              autoApproveAll: existingStored?.autoApproveAll ?? submitDraftAutoApproveAll,
            }
          : { text: otherExisting || toSend }
      );
    }
  };

  const handleKeyDown = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    if (e.nativeEvent.defaultPrevented || composerIme.isComposing(e)) return;

    if (isAutocompleteOpen) {
      if (e.key === 'Escape') {
        e.preventDefault();
        pendingMentionPickRef.current = null;
        if (rawTriggerKey) setDismissedTrigger(rawTriggerKey);
        return;
      }
      if (
        showMentionPopover &&
        mentionSearch.isStale &&
        selectedAcIndex >= virtualMentions.length
      ) {
        if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey && !e.altKey && !e.ctrlKey && !e.metaKey)) {
          e.preventDefault();
          if (mentionTrigger) pendingMentionPickRef.current = mentionTrigger.query;
          return;
        }
      }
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
        if (e.key === 'Tab' || (e.key === 'Enter' && !e.shiftKey && !e.altKey && !e.ctrlKey && !e.metaKey)) {
          e.preventDefault();
          if (showSlashPopover) {
            const matchedCmd = slashMatches[selectedAcIndex];
            const matchedSnippet = snippetMatches[selectedAcIndex - slashMatches.length];
            if (matchedCmd) {
              applySlashCompletion(matchedCmd.name);
            } else if (matchedSnippet) {
              applySnippetCompletion(matchedSnippet);
            }
          } else if (showMentionPopover) {
            const virtualOpt = virtualMentions[selectedAcIndex];
            const fileOpt = mentionMatches[selectedAcIndex - virtualMentions.length];
            if (virtualOpt) {
              void applyVirtualMention(virtualOpt.kind);
            } else if (!mentionSearch.isStale && fileOpt) {
              applyMentionCompletion(fileOpt.path);
            }
          }
          return;
        }
      }
    }

    if (e.key === 'Escape') {
      if (plusMenuOpen || modeMenuOpen || modelMenuOpen || contextPopoverOpen) {
        e.preventDefault();
        setPlusMenuOpen(false);
        setModeMenuOpen(false);
        setModelMenuOpen(false);
        setContextPopoverOpen(false);
        return;
      }
      if (editQueueStash) {
        e.preventDefault();
        cancelEditingQueueItem();
        return;
      }
      if (isRunning) {
        e.preventDefault();
        if (escArmed) {
          disarmEsc();
          void cancelActiveTurn();
        } else {
          armEsc();
        }
        return;
      }
    }

    // Alt+ArrowUp when input is empty recalls the latest queued prompt for editing (T3 Code convention)
    if (
      e.key === 'ArrowUp' &&
      e.altKey &&
      !e.ctrlKey &&
      !e.metaKey &&
      !e.shiftKey &&
      text.length === 0 &&
      trayItems.length > 0
    ) {
      e.preventDefault();
      e.stopPropagation();
      e.nativeEvent.stopImmediatePropagation();
      startEditingQueueItem(trayItems[trayItems.length - 1]);
      return;
    }

    // Per-thread prompt history cycling when caret rests on line 1 / last line
    if (!e.altKey && !e.ctrlKey && !e.metaKey && !e.shiftKey && !editQueueStash) {
      const targetEl = e.currentTarget;
      const selStart = targetEl.selectionStart ?? cursorPos;
      const selEnd = targetEl.selectionEnd ?? selStart;
      if (e.key === 'ArrowUp' && isCaretOnFirstLine(text, selStart, selEnd)) {
        const history = loadPromptHistory(threadKey);
        const stepped = stepPromptHistory(historyNavRef.current, history, text, 'up');
        if (stepped) {
          e.preventDefault();
          historyNavRef.current = stepped.state;
          liveDraftRef.current.text = stepped.text;
          setText(stepped.text);
          const pos = stepped.text.length;
          setCursorPos(pos);
          requestAnimationFrame(() => textareaRef.current?.setSelectionRange(pos, pos));
          return;
        }
      } else if (
        e.key === 'ArrowDown' &&
        historyNavRef.current.cursor >= 0 &&
        isCaretOnLastLine(text, selStart, selEnd)
      ) {
        const history = loadPromptHistory(threadKey);
        const stepped = stepPromptHistory(historyNavRef.current, history, text, 'down');
        if (stepped) {
          e.preventDefault();
          historyNavRef.current = stepped.state;
          liveDraftRef.current.text = stepped.text;
          setText(stepped.text);
          const pos = stepped.text.length;
          setCursorPos(pos);
          requestAnimationFrame(() => textareaRef.current?.setSelectionRange(pos, pos));
          return;
        }
      }
    }

    // Ctrl+Enter / Cmd+Shift+Enter promotes queued head immediately (always claimed when queue is non-empty)
    const isSteerHeadChord =
      e.key === 'Enter' &&
      !e.altKey &&
      ((e.ctrlKey && !e.metaKey) || (e.metaKey && e.shiftKey && !e.ctrlKey));
    if (isSteerHeadChord && trayItems.length > 0) {
      e.preventDefault();
      if (!editQueueStash && promotingQueueId === null) {
        void handlePromoteQueued(trayItems[0].queue_id);
      }
      return;
    }

    // Alt+Enter explicitly appends to the persisted thread queue while streaming
    if (e.key === 'Enter' && e.altKey && !e.shiftKey && !e.ctrlKey && !e.metaKey) {
      if (isRunning && activeSessionId && !editQueueStash && !/^\/btw(?:\s|$)/i.test(text.trim())) {
        e.preventDefault();
        handleQueueCurrentDraft();
        return;
      }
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

  const handleDragEnter = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    dragDepthRef.current += 1;
    setIsDraggingOver(true);
  };

  const handleDragOver = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
  };

  const handleDragLeave = () => {
    dragDepthRef.current = Math.max(0, dragDepthRef.current - 1);
    if (dragDepthRef.current === 0) {
      setIsDraggingOver(false);
    }
  };

  const handleDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    dragDepthRef.current = 0;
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
  const modes = activeSessionId ? (config?.modes ?? []) : (configTemplate?.modes ?? []);
  const isBypassActive = activeSessionId
    ? Boolean(activeSession?.auto_approve_all) ||
      Boolean(config?.auto_approve_all) ||
      activeSession?.mode === 'bypass' ||
      config?.current_mode_id === 'bypass'
    : draftAutoApproveAll || draftMode === 'bypass' || draftMode === 'auto_approve_all';
  const rawModeId = isBypassActive
    ? 'bypass'
    : activeSessionId
      ? config?.current_mode_id || activeSession?.mode || 'default'
      : draftMode || configTemplate?.current_mode_id || 'default';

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
    modeOptions.find((m) => m.id === rawModeId) ?? modeOptions[0];
  const currentModeId = activeModeObj?.id ?? rawModeId;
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
    if (!activeBtwCard?.answer) return;
    try {
      await navigator.clipboard.writeText(activeBtwCard.answer);
      setBtwCopied(true);
      setTimeout(() => setBtwCopied(false), 1800);
    } catch {
      pushToast({ kind: 'error', title: '复制失败' });
    }
  };

  const serverLabel = activeServer?.isLocal ? '此计算机' : activeServer?.name || '此计算机';

  return (
    <div className="mx-auto w-full max-w-[740px] px-5 pb-4 pt-1">
      {/* Floating Dismissible /btw Side-Question Answer Card (scoped per server::session) */}
      {activeBtwCard && (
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
                {activeBtwCard.question}
              </span>
              {activeBtwCard.durationMs ? (
                <span className="shrink-0 font-mono text-[10.5px] text-[var(--ink-faint)]">
                  {formatDurationMs(activeBtwCard.durationMs)}
                </span>
              ) : null}
            </div>
            <button
              type="button"
              onClick={() => dismissBtwCard(activeServerId, activeSessionId)}
              aria-label="Dismiss BTW answer"
              className="flex h-6 w-6 shrink-0 items-center justify-center rounded-full text-[var(--ink-faint)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>

          <div className="max-h-56 overflow-y-auto px-4 py-3 text-[13.5px]">
            {activeBtwCard.status === 'loading' ? (
              <div className="flex items-center gap-2 text-[12.5px] text-[var(--ink-muted)]">
                <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--accent)]" />
                <span>正在独立思考，不打断主任务、不污染主对话上下文…</span>
              </div>
            ) : activeBtwCard.status === 'error' ? (
              <div className="text-[12.5px] text-[var(--danger)]">{activeBtwCard.error}</div>
            ) : (
              <MarkdownBlock text={activeBtwCard.answer} />
            )}
          </div>

          {activeBtwCard.status === 'error' && (
            <div className="flex items-center justify-end gap-1.5 border-t border-[var(--border-subtle)] px-3 py-1.5">
              <button
                type="button"
                onClick={() => {
                  const restored = `/btw ${activeBtwCard.question}`;
                  liveDraftRef.current.text = restored;
                  setText(restored);
                  setCursorPos(restored.length);
                  dismissBtwCard(activeServerId, activeSessionId);
                  requestAnimationFrame(() => {
                    textareaRef.current?.focus();
                    textareaRef.current?.setSelectionRange(restored.length, restored.length);
                  });
                }}
                className="inline-flex items-center gap-1 rounded-lg px-2.5 py-1 text-[11.5px] text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <span>放回输入框</span>
              </button>
              <button
                type="button"
                onClick={() => void retryBtwCard()}
                className="inline-flex items-center gap-1 rounded-lg bg-[var(--bg-surface-subtle)] px-2.5 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
              >
                <RotateCw className="h-3 w-3" />
                <span>重试</span>
              </button>
            </div>
          )}

          {activeBtwCard.status === 'done' && (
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

      {/* Subtle session security warning from ACP `_meta['agy.security.warning']` */}
      {securityWarning && activeSessionId && (
        <div
          role="status"
          data-testid="session-security-warning"
          className="mb-2 flex items-center justify-between gap-2 rounded-xl border border-[var(--warn)]/30 bg-[var(--warn-soft)] px-3 py-1.5 text-[12px] text-[var(--warn)]"
        >
          <div className="flex min-w-0 items-center gap-1.5">
            <AlertTriangle className="h-3.5 w-3.5 shrink-0" />
            <span className="truncate" title={securityWarning}>
              {securityWarning}
            </span>
          </div>
          <button
            type="button"
            aria-label="Dismiss security warning"
            onClick={() => dismissSessionSecurityWarning(activeServerId, activeSessionId)}
            className="flex h-5 w-5 shrink-0 items-center justify-center rounded-full opacity-75 transition hover:opacity-100"
          >
            <X className="h-3 w-3" />
          </button>
        </div>
      )}

      {/* Autocomplete, Recessed Queued Runs Pullout & 2-Layer Docked Rounded Composer */}
      <div className="relative">
        <QueuedRunsTray
          items={trayItems}
          isRunning={isRunning}
          isParked={isQueueParked}
          editingQueueId={editQueueStash?.queueId ?? null}
          promotingQueueId={promotingQueueId}
          onPromote={(qid) => void handlePromoteQueued(qid)}
          onEdit={startEditingQueueItem}
          onRemove={(item) => {
            if (editQueueStash?.queueId === item.queue_id) {
              cancelEditingQueueItem();
            }
            if (item.isLocal) {
              removeLocalQueuedPrompt(item.queue_id);
            } else {
              void cancelQueuedPrompt(item.queue_id);
            }
          }}
          onReorderLocal={reorderLocalQueuedPrompts}
          onResume={() => void resumeQueuedPrompts()}
          onClearAll={() => {
            if (editQueueStash) cancelEditingQueueItem();
            void clearQueuedPrompts();
          }}
        />

        {showSlashPopover && (
          <div
            role="listbox"
            aria-label="Slash commands"
            className="absolute bottom-full -left-1 -right-1 z-30 mb-2 max-h-64 overflow-y-auto rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-2xl ring-1 ring-[var(--border-strong)]/50"
          >
            {showEmptySlashHint && (
              <div
                data-testid="slash-empty-hint"
                className="flex items-center gap-2 px-2.5 py-2 text-[12px] text-[var(--ink-faint)]"
              >
                <Slash className="h-3.5 w-3.5 shrink-0" />
                <span>
                  {activeSessionId
                    ? '当前会话暂未返回可用斜杠命令，仍可直接输入命令发送。'
                    : '暂未缓存动态斜杠命令；发送首条消息创建会话后将自动同步。'}
                </span>
              </div>
            )}
            {slashMatches.length > 0 && (
              <>
                <div className="mb-1 flex items-center gap-1.5 px-2.5 text-[11px] font-medium text-[var(--ink-faint)]">
                  <Slash className="h-3 w-3" />
                  <span>命令</span>
                </div>
                {slashMatches.map((cmd, idx) => (
                  <button
                    key={cmd.name}
                    ref={(el) => {
                      acOptionRefs.current[idx] = el;
                    }}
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
              </>
            )}
            {snippetMatches.length > 0 && (
              <div className={slashMatches.length > 0 ? 'mt-1.5 border-t border-[var(--border-subtle)] pt-1.5' : ''}>
                <div className="mb-1 flex items-center gap-1.5 px-2.5 text-[11px] font-medium text-[var(--ink-faint)]">
                  <Sparkles className="h-3 w-3" />
                  <span>片段 · Snippets</span>
                </div>
                {snippetMatches.map((snip, sIdx) => {
                  const flatIdx = slashMatches.length + sIdx;
                  return (
                    <button
                      key={snip.id}
                      ref={(el) => {
                        acOptionRefs.current[flatIdx] = el;
                      }}
                      type="button"
                      role="option"
                      data-testid={`slash-snippet-${snip.trigger}`}
                      aria-selected={flatIdx === selectedAcIndex}
                      onMouseDown={(e) => {
                        e.preventDefault();
                        applySnippetCompletion(snip);
                      }}
                      className={`flex w-full items-center justify-between gap-3 rounded-xl px-2.5 py-1.5 text-left text-[12.5px] transition ${
                        flatIdx === selectedAcIndex
                          ? 'bg-[var(--bg-surface-hover)] text-[var(--ink-primary)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-subtle)]'
                      }`}
                    >
                      <span className="inline-flex min-w-0 items-center gap-1.5">
                        <span className="font-mono font-medium text-[var(--accent-ink)]">
                          /{snip.trigger}
                        </span>
                        <span className="rounded-full bg-[var(--bg-surface-subtle)] px-1.5 py-px text-[10px] font-medium text-[var(--ink-faint)]">
                          片段
                        </span>
                      </span>
                      <span className="truncate text-[11.5px] text-[var(--ink-muted)]">
                        {snip.title}
                      </span>
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        )}

        {showMentionPopover && (
          <div
            role="listbox"
            aria-label="Workspace file mentions"
            aria-busy={mentionSearch.isSearching}
            className="absolute bottom-full -left-1 -right-1 z-30 mb-2 max-h-60 overflow-y-auto rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 shadow-2xl ring-1 ring-[var(--border-strong)]/50"
          >
            <div className="mb-1 flex items-center justify-between gap-2 px-2.5 text-[11px] font-medium text-[var(--ink-faint)]">
              <span className="inline-flex items-center gap-1.5">
                <AtSign className="h-3 w-3" />
                <span>引用工作区文件</span>
              </span>
              {mentionSearch.isSearching ? (
                <span className="inline-flex items-center gap-1 text-[10.5px]">
                  <Loader2 className="h-3 w-3 animate-spin" />
                  <span>搜索中…</span>
                </span>
              ) : mentionSearch.truncated ? (
                <span className="text-[10.5px]">仅显示前 2000 项</span>
              ) : null}
            </div>

            {virtualMentions.length > 0 && (
              <div className="mb-1.5 border-b border-[var(--border-subtle)] pb-1.5">
                {virtualMentions.map((vOpt, vIdx) => {
                  const selected = vIdx === selectedAcIndex;
                  const isBusy = loadingVirtualMention === vOpt.kind;
                  return (
                    <button
                      key={vOpt.kind}
                      ref={(el) => {
                        acOptionRefs.current[vIdx] = el;
                      }}
                      type="button"
                      role="option"
                      data-testid={`virtual-mention-${vOpt.kind}`}
                      aria-selected={selected}
                      disabled={loadingVirtualMention !== null}
                      onMouseDown={(e) => {
                        e.preventDefault();
                        void applyVirtualMention(vOpt.kind);
                      }}
                      className={`flex w-full items-center justify-between gap-3 rounded-xl px-2.5 py-1.5 text-left text-[12px] transition disabled:opacity-60 ${
                        selected
                          ? 'bg-[var(--bg-surface-hover)] text-[var(--ink-primary)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-subtle)]'
                      }`}
                    >
                      <span className="inline-flex items-center gap-1.5">
                        {isBusy ? (
                          <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]" />
                        ) : (
                          <Sparkles className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                        )}
                        <span className="font-mono font-medium text-[var(--accent-ink)]">
                          {vOpt.label}
                        </span>
                        <span className="rounded-full bg-[var(--accent-soft)] px-1.5 py-px text-[10px] font-medium text-[var(--accent-ink)]">
                          上下文
                        </span>
                      </span>
                      <span className="truncate text-[11px] text-[var(--ink-muted)]">
                        {vOpt.description}
                      </span>
                    </button>
                  );
                })}
              </div>
            )}

            {mentionSearch.error ? (
              <div className="px-2.5 py-2 text-[12px] text-[var(--danger)]">
                {mentionSearch.error}
              </div>
            ) : mentionMatches.length === 0 ? (
              virtualMentions.length === 0 ? (
                <div className="px-2.5 py-2 text-[12px] text-[var(--ink-faint)]">
                  {mentionSearch.isSearching ? '正在索引工作区文件…' : '无匹配文件'}
                </div>
              ) : null
            ) : (
              <div className={mentionSearch.isStale ? 'opacity-65 transition-opacity' : ''}>
                {mentionMatches.map((item, idx) => {
                  const flatIdx = virtualMentions.length + idx;
                  const selected = !mentionSearch.isStale && flatIdx === selectedAcIndex;
                  return (
                    <button
                      key={item.path}
                      ref={(el) => {
                        acOptionRefs.current[flatIdx] = el;
                      }}
                      type="button"
                      role="option"
                      aria-selected={selected}
                      onMouseDown={(e) => {
                        e.preventDefault();
                        if (!mentionSearch.isStale) {
                          applyMentionCompletion(item.path);
                        }
                      }}
                      title={refChipLabel('file', item.path)}
                      className={`flex w-full items-center justify-between gap-3 rounded-xl px-2.5 py-1.5 text-left font-mono text-[12px] transition ${
                        selected
                          ? 'bg-[var(--bg-surface-hover)] text-[var(--ink-primary)]'
                          : 'text-[var(--ink-secondary)] hover:bg-[var(--bg-surface-subtle)]'
                      }`}
                    >
                      <span className="flex min-w-0 shrink items-center gap-2">
                        <FileText className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" />
                        <span className="truncate font-medium text-[var(--ink-primary)]">
                          <HighlightRuns text={item.name} indices={item.nameMatches} />
                        </span>
                      </span>
                      {item.dir && (
                        <span className="min-w-0 truncate text-right text-[11px] text-[var(--ink-faint)]">
                          <HighlightRuns text={item.dir} indices={item.dirMatches} />
                        </span>
                      )}
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        )}


        {/* Main Soft-Rounded Composer Card */}
        <div
          onDragEnter={handleDragEnter}
          onDragOver={handleDragOver}
          onDragLeave={handleDragLeave}
          onDrop={handleDrop}
          className={`relative z-10 rounded-[22px] border bg-[var(--bg-surface)] shadow-[var(--shadow-composer)] transition-colors ${
            isDraggingOver
              ? 'border-[var(--accent)] ring-2 ring-[var(--accent-soft)]'
              : editQueueStash
                ? 'border-[var(--accent)]/60'
                : 'border-[var(--border-card)] focus-within:border-[var(--border-strong)]'
          }`}
        >
          {/* Inline editing status indicator for a local queued prompt */}
          {editQueueStash && (
            <div
              data-testid="editing-queued-banner"
              className="flex items-center justify-between gap-2 rounded-t-[21px] border-b border-[var(--border-subtle)] bg-[var(--accent-soft)]/55 px-4 py-1.5 text-[11.5px] text-[var(--accent-ink)]"
            >
              <span className="font-medium">正在编辑待发送队列消息</span>
              <div className="flex items-center gap-2">
                <button
                  type="button"
                  onClick={cancelEditingQueueItem}
                  className="text-[var(--ink-muted)] transition hover:text-[var(--ink-primary)]"
                >
                  取消 (Esc)
                </button>
                <button
                  type="button"
                  onClick={saveEditingQueueItem}
                  className="font-medium underline-offset-2 hover:underline"
                >
                  保存 (Enter)
                </button>
              </div>
            </div>
          )}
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
              data-testid="composer-prompt-input"
              aria-label="Prompt input"
              value={text}
              onChange={(e) => {
                historyNavRef.current = INITIAL_HISTORY_NAV;
                liveDraftRef.current.text = e.target.value;
                setText(e.target.value);
                setCursorPos(e.target.selectionStart ?? e.target.value.length);
              }}
              onSelect={(e) =>
                setCursorPos((e.target as HTMLTextAreaElement).selectionStart ?? text.length)
              }
              {...composerIme.compositionProps}
              onKeyDown={handleKeyDown}
              onPaste={handlePaste}
              placeholder={
                editQueueStash
                  ? '编辑排队消息…（Enter 保存 · Esc 取消）'
                  : isRunning
                    ? '输入以插话 (Enter) · 加入队列 (Alt+Enter) · 双击 Esc 停止'
                    : activeSessionId
                      ? '随心输入…（/ 命令 · /btw 侧边提问 · @ 文件）'
                      : draftProject
                        ? `在 ${draftProject.name} 中随心输入…（/ 命令 · @ 文件）`
                        : '随心输入…（/ 命令 · @ 文件）'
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
                  title={activeSessionId ? '附件、/ 命令、/btw 与会话选项' : '附件、/ 命令与会话选项'}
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
                      data-testid="composer-plus-slash"
                      onClick={() => {
                        setPlusMenuOpen(false);
                        const current = liveDraftRef.current.text;
                        const trimmedStart = current.trimStart();
                        if (trimmedStart.startsWith('/')) {
                          const firstSpace = trimmedStart.search(/\s/);
                          const pos = firstSpace === -1 ? trimmedStart.length : firstSpace;
                          replaceDraftText(trimmedStart, pos);
                        } else {
                          const next = trimmedStart ? `/${trimmedStart}` : '/';
                          replaceDraftText(next, 1);
                        }
                      }}
                      className="flex w-full items-center gap-2.5 rounded-xl px-2.5 py-2 text-left text-[12.5px] text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
                    >
                      <Slash className="h-4 w-4 text-[var(--accent)]" strokeWidth={1.7} />
                      <div className="min-w-0">
                        <div className="leading-tight">斜杠命令 (/)</div>
                        <div className="text-[10.5px] text-[var(--ink-faint)]">
                          插入 / 浏览可用命令与片段
                        </div>
                      </div>
                    </button>

                    {activeSessionId && (
                      <button
                        type="button"
                        data-testid="composer-plus-btw"
                        onClick={() => {
                          setPlusMenuOpen(false);
                          const current = liveDraftRef.current.text;
                          const trimmedStart = current.trimStart();
                          const next = /^\/btw(?:\s|$)/i.test(trimmedStart)
                            ? trimmedStart
                            : `/btw ${current}`;
                          replaceDraftText(next, next.length);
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
                    )}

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
                              {...extraDirIme.compositionProps}
                              onKeyDown={(e) => {
                                if (extraDirIme.isComposing(e)) return;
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

              {/* Execution Mode Soft Button (available both in active sessions and on new-thread drafts) */}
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
                        {activeSessionId ? '执行权限模式' : '新对话默认执行权限模式'}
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
                                if (isBypassOpt && !isBypassActive) {
                                  setConfirmBypassInMenu(true);
                                  return;
                                }
                                setConfirmBypassInMenu(false);
                                setModeMenuOpen(false);
                                if (!activeSessionId) {
                                  setDraftMode(isBypassOpt ? 'bypass' : m.id, isBypassOpt);
                                } else if (!isBypassOpt) {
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
                      {confirmBypassInMenu && (
                        <div
                          data-testid="composer-bypass-confirm"
                          className="mt-1.5 rounded-xl border border-[var(--warn)]/45 bg-[var(--warn-soft)] p-2 text-[11.5px] text-[var(--warn)]"
                        >
                          <p className="m-0 font-medium leading-snug">
                            开启后将自动批准所有工具与命令执行，确认切换为完全访问？
                          </p>
                          <div className="mt-2 flex items-center justify-end gap-1.5">
                            <button
                              ref={cancelBypassBtnRef}
                              type="button"
                              onClick={() => setConfirmBypassInMenu(false)}
                              className="rounded-md bg-[var(--bg-surface)] px-2 py-0.5 text-[11px] font-medium text-[var(--ink-secondary)] ring-1 ring-[var(--border-subtle)] transition hover:text-[var(--ink-primary)]"
                            >
                              取消
                            </button>
                            <button
                              type="button"
                              onKeyDown={(e) => {
                                if (e.key === 'Enter') e.preventDefault();
                              }}
                              onClick={() => {
                                setConfirmBypassInMenu(false);
                                setModeMenuOpen(false);
                                if (!activeSessionId) {
                                  setDraftMode('bypass', true);
                                } else {
                                  void patchActiveSessionConfig({
                                    mode: 'bypass',
                                    auto_approve_all: true,
                                  });
                                }
                              }}
                              className="rounded-md bg-[var(--warn)] px-2 py-0.5 text-[11px] font-semibold text-white transition hover:brightness-95"
                            >
                              确认开启
                            </button>
                          </div>
                        </div>
                      )}
                    </div>
                  )}
              </div>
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
                    className="flex h-8 max-w-[260px] items-center gap-1.5 rounded-xl px-2.5 text-[13px] transition hover:bg-black/[0.04] dark:hover:bg-white/[0.06]"
                  >
                    <span className="truncate font-normal text-[var(--ink-secondary)]">
                      {activeModelChoice?.label ||
                        activeSession?.model ||
                        (modelOption && modelOption.options.length > 0
                          ? modelOption.options[0].label
                          : recentModelConfig?.model) ||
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
                    className="flex h-8 max-w-[260px] items-center gap-1.5 rounded-xl px-2.5 text-[13px] text-[var(--ink-secondary)]"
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

              {/* Circular Stop / Queue / Send Action Button(s) strictly at far bottom-right */}
              {isRunning && !hasDraftInput && !editQueueStash ? (
                <button
                  type="button"
                  onClick={(e) => {
                    disarmEsc();
                    void cancelActiveTurn({ restoreToDraft: e.shiftKey });
                  }}
                  title="停止生成（双击 Esc，Shift+点击停止并撤回输入）"
                  aria-label="Stop generation"
                  className="flex h-[34px] w-[34px] shrink-0 items-center justify-center rounded-full bg-[var(--ink-primary)] text-[var(--bg-surface)] transition hover:opacity-90"
                >
                  <Square className="h-3 w-3 fill-current" />
                </button>
              ) : (
                <div className="flex shrink-0 items-center gap-1.5">
                  {isRunning &&
                    activeSessionId &&
                    !editQueueStash &&
                    text.trim().length > 0 &&
                    !/^\/btw(?:\s|$)/i.test(text.trim()) && (
                      <button
                        type="button"
                        data-testid="queue-prompt-button"
                        onClick={handleQueueCurrentDraft}
                        title="加入待发送队列，等待当前轮次完成 (Alt+Enter)"
                        className="inline-flex h-8 shrink-0 items-center gap-1 whitespace-nowrap rounded-full border border-[var(--border-strong)] bg-[var(--bg-surface-subtle)] px-2.5 text-[11.5px] font-medium text-[var(--ink-secondary)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
                      >
                        <ListPlus className="h-3.5 w-3.5" />
                        <span>排队</span>
                      </button>
                    )}
                  {isRunning && (
                    <button
                      type="button"
                      onClick={(e) => {
                        disarmEsc();
                        void cancelActiveTurn({ restoreToDraft: e.shiftKey });
                      }}
                      title="停止当前生成（双击 Esc）"
                      aria-label="Stop generation"
                      className="flex h-[32px] w-[32px] shrink-0 items-center justify-center rounded-full bg-[var(--bg-surface-subtle)] text-[var(--ink-secondary)] transition hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                    >
                      <Square className="h-3 w-3 fill-current" />
                    </button>
                  )}
                  <button
                    type="button"
                    disabled={editQueueStash ? !text.trim() : !canSend}
                    onClick={() => void handleSubmit()}
                    title={
                      editQueueStash
                        ? '保存排队消息 (Enter)'
                        : isRunning
                          ? '立即插话发送 (Enter) · 加入队列 (Alt+Enter)'
                          : activeSessionId
                            ? '发送 (Enter)'
                            : '开始对话并发送 (Enter)'
                    }
                    aria-label={editQueueStash ? 'Save queued prompt' : 'Send prompt'}
                    className={`flex h-[34px] w-[34px] shrink-0 items-center justify-center rounded-full transition ${
                      (editQueueStash ? Boolean(text.trim()) : canSend)
                        ? 'bg-[var(--ink-primary)] text-[var(--bg-surface)] hover:opacity-90'
                        : 'bg-[#9e9ea4]/65 text-white dark:bg-[#4a4a52]/75 dark:text-[#1a1a1e]'
                    }`}
                  >
                    {editQueueStash ? (
                      <Check className="h-4 w-4" strokeWidth={2.3} />
                    ) : isSendingPrompt ? (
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
        {/* Codex-style context footer BELOW the composer: machine · workspace · branch · sandbox | context ring */}
        <div
          data-testid="composer-context-strip"
          className="mt-1.5 flex items-center justify-between gap-2 px-2.5 text-[12px] text-[var(--ink-muted)]"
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

            {(activeSession?.pool === 'sandbox' || (!activeSessionId && draftSandbox)) && (
              <span className="inline-flex shrink-0 items-center gap-1 rounded-full bg-[var(--ok-soft)] px-2 py-0.5 text-[10.5px] font-medium text-[var(--ok)]">
                <Shield className="h-3 w-3" />
                <span>Sandbox</span>
              </span>
            )}
          </div>

          <div className="flex shrink-0 items-center gap-2">
            {escArmed && isRunning && (
              <span
                role="status"
                data-testid="double-esc-hint"
                className="inline-flex shrink-0 items-center rounded-full bg-[var(--warn-soft)] px-2 py-0.5 text-[11px] font-medium text-[var(--warn)]"
              >
                再按一次 Esc 停止生成
              </span>
            )}
            {showHighContextCompactPill && (
              <button
                type="button"
                data-testid="high-context-compact-pill"
                onClick={triggerCompact}
                title="上下文占用已达 80% 以上，点击执行 /compact 压缩上下文"
                className="inline-flex h-5 shrink-0 items-center rounded-full border border-[var(--warn)]/35 bg-[var(--warn-soft)] px-2 font-mono text-[10.5px] font-medium text-[var(--warn)] transition hover:brightness-95"
              >
                /compact
              </button>
            )}
            {(contextUsage || resolvedMetrics) && (
              <div className="relative" ref={contextRef}>
                <button
                  type="button"
                  aria-label="Context and performance analytics"
                  onClick={() => setContextPopoverOpen((v) => !v)}
                  title={
                    isContextUsageStale
                      ? '压缩已触发，等待最新上下文用量更新'
                      : '上下文占用、TPS 与缓存统计'
                  }
                  className="flex h-6 items-center gap-1.5 rounded-full px-2 text-[11.5px] text-[var(--ink-muted)] transition hover:bg-black/[0.04] hover:text-[var(--ink-primary)] dark:hover:bg-white/[0.06]"
                >
                  {contextUsage ? (
                    <>
                      <ContextRing percent={contextUsage.usage_percent} />
                      <span
                        data-testid={isContextUsageStale ? 'context-usage-stale' : undefined}
                        className={`font-mono text-[11px] tabular-nums ${
                          isContextUsageStale ? 'italic opacity-70' : ''
                        }`}
                      >
                        {isContextUsageStale ? '~' : ''}
                        {Math.round(contextUsage.usage_percent)}%
                      </span>
                    </>
                  ) : (
                    <>
                      <Gauge className="h-3.5 w-3.5 text-[var(--ink-muted)]" />
                      <span className="font-mono text-[11px]">
                        {resolvedMetrics &&
                        resolvedMetrics.last_generation_tps > 0 &&
                        (resolvedMetrics.total_generation_ms >= MIN_GENERATION_DURATION_MS ||
                          (resolvedMetrics.samples?.generation_ms ?? 0) >=
                            MIN_GENERATION_DURATION_MS)
                          ? formatTps(resolvedMetrics.last_generation_tps)
                          : '统计'}
                      </span>
                    </>
                  )}
                </button>

                {contextPopoverOpen && (
                  <ContextPopover
                    usage={contextUsage}
                    metrics={resolvedMetrics}
                    onCompact={triggerCompact}
                  />
                )}
              </div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}

function HighlightRuns({ text, indices }: { text: string; indices: readonly number[] }) {
  const runs = splitHighlightRuns(text, indices);
  return (
    <>
      {runs.map((run, idx) =>
        run.matched ? (
          <mark
            key={idx}
            className="rounded-[2px] bg-[var(--accent-soft)] px-0 font-semibold text-[var(--accent-ink)]"
          >
            {run.text}
          </mark>
        ) : (
          <span key={idx}>{run.text}</span>
        )
      )}
    </>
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

  const hasValidSessionGen = Boolean(
    metrics &&
      (metrics.total_generation_ms >= MIN_GENERATION_DURATION_MS ||
        (metrics.samples?.generation_ms ?? 0) >= MIN_GENERATION_DURATION_MS)
  );
  const primaryLastTps =
    hasValidSessionGen && metrics && metrics.last_generation_tps > 0
      ? metrics.last_generation_tps
      : 0;
  const primaryAvgTps =
    hasValidSessionGen && metrics && metrics.avg_generation_tps > 0
      ? metrics.avg_generation_tps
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
            {metrics && (metrics.last_tps > 0 || metrics.avg_tps > 0) && (
              <div className="flex justify-between">
                <span>Overall TPS</span>
                <span className="font-mono text-[var(--ink-secondary)]">
                  {metrics.last_tps > 0 ? formatTps(metrics.last_tps) : '—'}
                  {metrics.avg_tps > 0 ? ` (avg ${metrics.avg_tps.toFixed(1)})` : ''}
                </span>
              </div>
            )}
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
