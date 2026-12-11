import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent as ReactKeyboardEvent,
  type PointerEvent as ReactPointerEvent,
  type TouchEvent as ReactTouchEvent,
  type WheelEvent as ReactWheelEvent,
} from 'react';
import {
  ArrowDown,
  ArrowLeft,
  Clock,
  Folder,
  Info,
  KeyRound,
  Loader2,
  MessageSquare,
  RefreshCw,
  Shield,
  ShieldAlert,
  Users,
  X,
} from 'lucide-react';
import {
  MIN_STICKY_VIEWPORT_HEIGHT_PX,
  useStickyPromptClip,
} from '../lib/useStickyPromptClip';
import { buildChatTimelineEntries } from '../state/chatAccumulator';
import { PROJECT_FILTER_NONE, sessionKey, useAppStore } from '../state/useAppStore';
import type {
  AttachmentSummary,
  ChatItem,
  ChatTimelineEntry,
  CheckpointInfo,
  PendingPermission,
  ProjectSummary,
  SessionSummary,
} from '../types/models';
import { BranchSwitcher } from './BranchSwitcher';
import { BrandMark } from './BrandMark';
import { Composer } from './Composer';
import { ConversationFindBar } from './ConversationFindBar';
import { PermissionBar } from './PermissionBar';
import { CheckpointTurnFooter, TimelineEntryView } from './TimelineItems';
import { TurnOutlineRail, type TurnOutlineItem } from './TurnOutlineRail';

export const STICKY_BOTTOM_THRESHOLD_PX = 48;
export const SCROLL_POSITION_EPSILON_PX = 1.5;
const JUMP_PILL_MIN_SCROLL_DISTANCE_PX = 160;
const PROGRAMMATIC_SCROLL_GRACE_MS = 160;
const TOUCH_DIRECTION_SLOP_PX = 2;

export interface ScrollMetrics {
  scrollTop: number;
  scrollHeight: number;
  clientHeight: number;
}

export interface StickyScrollState {
  isPinned: boolean;
  upwardIntent: boolean;
  lastMetrics: ScrollMetrics | null;
  pendingProgrammaticTargetTop: number | null;
  pendingProgrammaticExpiresAtMs: number;
}

export interface ScrollReconcileResult {
  nextState: StickyScrollState;
  wasProgrammatic: boolean;
}

function getNowMs(): number {
  return typeof performance !== 'undefined' ? performance.now() : Date.now();
}

function readScrollMetrics(el: Pick<HTMLElement, 'scrollTop' | 'scrollHeight' | 'clientHeight'>): ScrollMetrics {
  return {
    scrollTop: el.scrollTop,
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
  };
}

function isEditableEventTarget(target: EventTarget | null): boolean {
  if (!target || typeof target !== 'object') return false;
  const el = target as { tagName?: string; isContentEditable?: boolean };
  if (el.isContentEditable) return true;
  const tag = el.tagName?.toUpperCase();
  return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT';
}

export function getMaxScrollTop(metrics: ScrollMetrics): number {
  return Math.max(0, metrics.scrollHeight - metrics.clientHeight);
}

export function getDistanceFromBottom(metrics: ScrollMetrics): number {
  return Math.max(0, metrics.scrollHeight - metrics.scrollTop - metrics.clientHeight);
}

export function isAtStickyBottom(
  metrics: ScrollMetrics,
  thresholdPx: number = STICKY_BOTTOM_THRESHOLD_PX
): boolean {
  return getDistanceFromBottom(metrics) <= thresholdPx;
}

export function canScrollVertically(metrics: ScrollMetrics): boolean {
  return getMaxScrollTop(metrics) > SCROLL_POSITION_EPSILON_PX;
}

export function createInitialStickyScrollState(initialPinned = true): StickyScrollState {
  return {
    isPinned: initialPinned,
    upwardIntent: false,
    lastMetrics: null,
    pendingProgrammaticTargetTop: null,
    pendingProgrammaticExpiresAtMs: 0,
  };
}

export function clearPendingProgrammaticScroll(state: StickyScrollState): StickyScrollState {
  if (state.pendingProgrammaticTargetTop === null) return state;
  return {
    ...state,
    pendingProgrammaticTargetTop: null,
    pendingProgrammaticExpiresAtMs: 0,
  };
}

export function markUserUpwardScrollIntent(
  state: StickyScrollState,
  metrics: ScrollMetrics,
  allowUnpinWhenNotScrollable = false
): StickyScrollState {
  if (!allowUnpinWhenNotScrollable && !canScrollVertically(metrics)) {
    return clearPendingProgrammaticScroll(state);
  }
  return {
    isPinned: false,
    upwardIntent: true,
    lastMetrics: metrics,
    pendingProgrammaticTargetTop: null,
    pendingProgrammaticExpiresAtMs: 0,
  };
}

export function markUserDownwardScrollIntent(
  state: StickyScrollState,
  metrics: ScrollMetrics,
  thresholdPx: number = STICKY_BOTTOM_THRESHOLD_PX
): StickyScrollState {
  return {
    ...state,
    isPinned: state.isPinned || isAtStickyBottom(metrics, thresholdPx),
    upwardIntent: false,
    lastMetrics: state.lastMetrics ?? metrics,
  };
}

export function recordProgrammaticBottomScroll(
  state: StickyScrollState,
  afterMetrics: ScrollMetrics,
  didWriteScrollTop: boolean,
  forcePin: boolean,
  nowMs: number,
  graceMs: number = PROGRAMMATIC_SCROLL_GRACE_MS
): StickyScrollState {
  const hasActivePending =
    state.pendingProgrammaticTargetTop !== null && nowMs <= state.pendingProgrammaticExpiresAtMs;
  return {
    isPinned: forcePin ? true : state.isPinned,
    upwardIntent: forcePin ? false : state.upwardIntent,
    lastMetrics: afterMetrics,
    pendingProgrammaticTargetTop: didWriteScrollTop
      ? getMaxScrollTop(afterMetrics)
      : hasActivePending
        ? state.pendingProgrammaticTargetTop
        : null,
    pendingProgrammaticExpiresAtMs: didWriteScrollTop
      ? nowMs + graceMs
      : hasActivePending
        ? state.pendingProgrammaticExpiresAtMs
        : 0,
  };
}

export function reconcileScrollEvent(
  state: StickyScrollState,
  metrics: ScrollMetrics,
  nowMs: number,
  thresholdPx: number = STICKY_BOTTOM_THRESHOLD_PX
): ScrollReconcileResult {
  // Consume delayed scroll events emitted by our own instant scrollTop write, unless
  // the user already expressed upward intent or moved away from the programmatic target.
  if (
    state.pendingProgrammaticTargetTop !== null &&
    nowMs <= state.pendingProgrammaticExpiresAtMs &&
    !state.upwardIntent
  ) {
    const targetTop = state.pendingProgrammaticTargetTop;
    const matchesTarget =
      Math.abs(metrics.scrollTop - targetTop) <= SCROLL_POSITION_EPSILON_PX ||
      (metrics.scrollTop >= targetTop - SCROLL_POSITION_EPSILON_PX &&
        getDistanceFromBottom(metrics) <= SCROLL_POSITION_EPSILON_PX);
    if (matchesTarget) {
      return {
        nextState: {
          isPinned: state.isPinned,
          upwardIntent: false,
          lastMetrics: metrics,
          pendingProgrammaticTargetTop: null,
          pendingProgrammaticExpiresAtMs: 0,
        },
        wasProgrammatic: true,
      };
    }
  }

  const distance = getDistanceFromBottom(metrics);
  const maxTop = getMaxScrollTop(metrics);
  const atThreshold = distance <= thresholdPx;
  const atExactBottom = distance <= SCROLL_POSITION_EPSILON_PX;

  if (maxTop <= SCROLL_POSITION_EPSILON_PX) {
    return {
      nextState: {
        isPinned: true,
        upwardIntent: false,
        lastMetrics: metrics,
        pendingProgrammaticTargetTop: null,
        pendingProgrammaticExpiresAtMs: 0,
      },
      wasProgrammatic: false,
    };
  }

  const prev = state.lastMetrics;
  const hasPriorLayout =
    prev !== null &&
    (prev.scrollHeight > SCROLL_POSITION_EPSILON_PX ||
      prev.clientHeight > SCROLL_POSITION_EPSILON_PX);

  if (!hasPriorLayout) {
    return {
      nextState: {
        isPinned: !state.upwardIntent && atThreshold,
        upwardIntent: state.upwardIntent,
        lastMetrics: metrics,
        pendingProgrammaticTargetTop: null,
        pendingProgrammaticExpiresAtMs: 0,
      },
      wasProgrammatic: false,
    };
  }

  const scrollTopDelta = metrics.scrollTop - prev.scrollTop;
  const scrollHeightDelta = metrics.scrollHeight - prev.scrollHeight;
  const prevMaxTop = getMaxScrollTop(prev);
  const clampedByShrink = maxTop < prevMaxTop - SCROLL_POSITION_EPSILON_PX && atExactBottom;
  const movedUp = scrollTopDelta < -SCROLL_POSITION_EPSILON_PX && !clampedByShrink;
  const movedDown = scrollTopDelta > SCROLL_POSITION_EPSILON_PX;
  const stationary = Math.abs(scrollTopDelta) <= SCROLL_POSITION_EPSILON_PX;
  const anchorCompensatedGrowth =
    movedDown &&
    prevMaxTop > SCROLL_POSITION_EPSILON_PX &&
    scrollHeightDelta > SCROLL_POSITION_EPSILON_PX &&
    scrollTopDelta <= scrollHeightDelta + SCROLL_POSITION_EPSILON_PX;

  let nextPinned = state.isPinned;
  let nextUpwardIntent = state.upwardIntent;

  if (state.isPinned) {
    if (movedUp || state.upwardIntent) {
      nextPinned = false;
      nextUpwardIntent = true;
    } else if (atThreshold || clampedByShrink || stationary || anchorCompensatedGrowth) {
      nextPinned = true;
      nextUpwardIntent = false;
    } else {
      nextPinned = false;
      nextUpwardIntent = false;
    }
  } else if (movedUp) {
    nextPinned = false;
    nextUpwardIntent = true;
  } else if (movedDown) {
    nextUpwardIntent = false;
    nextPinned = atThreshold;
  } else if (
    !state.upwardIntent &&
    atExactBottom &&
    maxTop < prevMaxTop - SCROLL_POSITION_EPSILON_PX
  ) {
    nextPinned = true;
    nextUpwardIntent = false;
  }

  return {
    nextState: {
      isPinned: nextPinned,
      upwardIntent: nextUpwardIntent,
      lastMetrics: metrics,
      pendingProgrammaticTargetTop: null,
      pendingProgrammaticExpiresAtMs: 0,
    },
    wasProgrammatic: false,
  };
}

function isErrorChatItem(item: ChatItem): boolean {
  if (item.kind === 'error_notice') return true;
  return item.kind === 'tool_call' && item.status === 'failed';
}

const EMPTY_SESSIONS: SessionSummary[] = [];
const EMPTY_PROJECTS: ProjectSummary[] = [];
const EMPTY_CHAT_ITEMS: ChatItem[] = [];
const EMPTY_CHECKPOINTS: CheckpointInfo[] = [];

interface TimelineTurnSection {
  turnKey: string;
  turnId: string;
  userEntry: Extract<ChatTimelineEntry, { type: 'single' }> | null;
  bodyEntries: ChatTimelineEntry[];
  checkpointTargetKey: string | null;
}

function groupEntriesByTurn(entries: readonly ChatTimelineEntry[]): TimelineTurnSection[] {
  const sections: TimelineTurnSection[] = [];
  let current: TimelineTurnSection | null = null;

  for (const entry of entries) {
    if (entry.type === 'single' && entry.item.kind === 'user_message') {
      current = {
        turnKey: entry.stableKey,
        turnId: entry.item.turnId,
        userEntry: entry,
        bodyEntries: [],
        checkpointTargetKey: null,
      };
      sections.push(current);
      continue;
    }
    if (!current) {
      current = {
        turnKey: `lead_${entry.stableKey}`,
        turnId: '',
        userEntry: null,
        bodyEntries: [],
        checkpointTargetKey: null,
      };
      sections.push(current);
    }
    current.bodyEntries.push(entry);
    if (entry.type === 'single' && entry.item.kind === 'agent_message' && !entry.item.isStreaming) {
      current.checkpointTargetKey = entry.stableKey;
    }
  }
  return sections;
}

export function ChatCanvas() {
  const demoMode = useAppStore((s) => s.demoMode);
  const servers = useAppStore((s) => s.servers);
  const activeServerId = useAppStore((s) => s.activeServerId);
  const activeSessionId = useAppStore((s) => s.activeSessionId);
  const sessions = useAppStore((s) => s.sessionsByServer[s.activeServerId]) ?? EMPTY_SESSIONS;
  const projects = useAppStore((s) => s.projectsByServer[s.activeServerId]) ?? EMPTY_PROJECTS;
  const draftProjectId = useAppStore((s) => s.draftProjectId);
  const draftSandbox = useAppStore((s) => s.draftSandbox);
  const parentBreadcrumb = useAppStore((s) => s.parentBreadcrumb);
  const pendingPermissions = useAppStore((s) => s.pendingPermissions);
  const checkpointsUnsupported = useAppStore((s) =>
    Boolean(s.unsupportedCapabilitiesByServer[s.activeServerId]?.checkpoints)
  );

  const key = activeSessionId ? sessionKey(activeServerId, activeSessionId) : '';
  const items = useAppStore((s) => (key ? s.chatItemsBySession[key] : undefined)) ?? EMPTY_CHAT_ITEMS;
  const checkpoints =
    useAppStore((s) => (key ? s.checkpointsBySession[key] : undefined)) ?? EMPTY_CHECKPOINTS;
  const pendingDraftMessage = useAppStore((s) => s.pendingDraftMessage);
  const localPromptSend = useAppStore((s) => s.localPromptSend);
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
  const loadCheckpoints = useAppStore((s) => s.loadCheckpoints);
  const getCheckpointDiff = useAppStore((s) => s.getCheckpointDiff);
  const restoreCheckpoint = useAppStore((s) => s.restoreCheckpoint);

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

  const turnSections = useMemo(() => groupEntriesByTurn(entries), [entries]);

  const checkpointByTurnId = useMemo(() => {
    const map = new Map<string, CheckpointInfo>();
    for (const cp of checkpoints) {
      if (cp.turn_id && !map.has(cp.turn_id)) {
        map.set(cp.turn_id, cp);
      }
    }
    return map;
  }, [checkpoints]);

  const activeSessionPerms = useMemo(
    () =>
      pendingPermissions.filter(
        (p) => p.server_id === activeServerId && p.session_id === activeSessionId
      ),
    [pendingPermissions, activeServerId, activeSessionId]
  );

  const outlineTurns = useMemo<TurnOutlineItem[]>(
    () =>
      turnSections
        .filter((s) => s.userEntry !== null)
        .map((section, idx) => {
          const rawText =
            section.userEntry?.item.kind === 'user_message' ? section.userEntry.item.text : '';
          const compact = rawText.replace(/\s+/g, ' ').trim();
          const label = compact
            ? compact.length > 110
              ? `${compact.slice(0, 110)}…`
              : compact
            : `第 ${idx + 1} 轮`;
          const hasError = section.bodyEntries.some((entry) =>
            entry.type === 'single'
              ? isErrorChatItem(entry.item)
              : entry.items.some(isErrorChatItem)
          );
          const checkpoint = section.turnId ? checkpointByTurnId.get(section.turnId) ?? null : null;
          return { turnKey: section.turnKey, label, hasError, checkpoint };
        }),
    [turnSections, checkpointByTurnId]
  );

  const tailItemForFind = displayItems[displayItems.length - 1];
  const findContentVersion =
    displayItems.length * 100_000 +
    (tailItemForFind && 'text' in tailItemForFind ? tailItemForFind.text.length : 0);

  const mainRef = useRef<HTMLElement>(null);
  const viewportHostRef = useRef<HTMLDivElement>(null);
  const scrollRef = useRef<HTMLDivElement>(null);
  const scrollContentRef = useRef<HTMLDivElement>(null);
  const footerDockRef = useRef<HTMLDivElement>(null);
  const approvalHostRef = useRef<HTMLDivElement>(null);
  const prevItemCountRef = useRef(displayItems.length);
  const prevTailLenRef = useRef(0);
  const stickyStateRef = useRef<StickyScrollState>(createInitialStickyScrollState(true));
  const lastTouchYRef = useRef<number | null>(null);
  const pendingInitialScrollKeyRef = useRef<string | null>(null);
  const seenOptimisticIdsRef = useRef<Set<string>>(new Set());
  const lastHandledSendNonceRef = useRef<number>(localPromptSend?.nonce ?? 0);

  const [isPinnedToBottom, setIsPinnedToBottom] = useState(true);
  const [farFromBottom, setFarFromBottom] = useState(false);
  const [approvalPinnedVisible, setApprovalPinnedVisible] = useState(false);
  const [viewportWidth, setViewportWidth] = useState(0);
  const [scrollClientHeight, setScrollClientHeight] = useState(0);
  const [unseenUpdates, setUnseenUpdates] = useState(0);
  const [rewindNoticeVisible, setRewindNoticeVisible] = useState(false);

  const measureApprovalVisible = useCallback(() => {
    const el = approvalHostRef.current?.querySelector<HTMLElement>('[data-approval-stack]');
    if (!el || typeof window === 'undefined') return false;
    const rect = el.getBoundingClientRect();
    if (rect.height <= 0) return false;
    return rect.top >= 0 && rect.bottom <= window.innerHeight + 4;
  }, []);

  const syncScrollMetrics = useCallback(
    (recordLastMetrics = true) => {
      const el = scrollRef.current;
      if (!el) return;
      const metrics = readScrollMetrics(el);
      if (recordLastMetrics) {
        stickyStateRef.current = {
          ...stickyStateRef.current,
          lastMetrics: metrics,
        };
      }
      const distanceFromBottom = getDistanceFromBottom(metrics);
      const isFar = distanceFromBottom >= JUMP_PILL_MIN_SCROLL_DISTANCE_PX;
      setFarFromBottom(isFar);
      const nextH = Math.round(metrics.clientHeight);
      setScrollClientHeight((prev) => (prev === nextH ? prev : nextH));
      setApprovalPinnedVisible(measureApprovalVisible());
      if (stickyStateRef.current.isPinned && isAtStickyBottom(metrics)) {
        setUnseenUpdates(0);
      }
    },
    [measureApprovalVisible]
  );

  const postScrollRafRef = useRef<number | null>(null);

  useEffect(
    () => () => {
      if (postScrollRafRef.current !== null) {
        cancelAnimationFrame(postScrollRafRef.current);
        postScrollRafRef.current = null;
      }
    },
    []
  );

  const scheduleApprovalMeasure = useCallback(() => {
    if (typeof requestAnimationFrame === 'undefined') {
      setApprovalPinnedVisible(measureApprovalVisible());
      return;
    }
    if (postScrollRafRef.current !== null) return;
    postScrollRafRef.current = requestAnimationFrame(() => {
      postScrollRafRef.current = null;
      setApprovalPinnedVisible(measureApprovalVisible());
    });
  }, [measureApprovalVisible]);

  const applyBottomScrollInstant = useCallback(
    (el: HTMLDivElement, forcePin: boolean) => {
      // Read geometry before writing scrollTop; avoid an immediate post-write reflow read.
      const before = readScrollMetrics(el);
      const needsWrite = getDistanceFromBottom(before) > SCROLL_POSITION_EPSILON_PX;
      if (needsWrite) {
        el.scrollTop = before.scrollHeight;
      }
      const after = needsWrite
        ? {
            scrollTop: Math.max(0, before.scrollHeight - before.clientHeight),
            scrollHeight: before.scrollHeight,
            clientHeight: before.clientHeight,
          }
        : before;
      stickyStateRef.current = recordProgrammaticBottomScroll(
        stickyStateRef.current,
        after,
        needsWrite,
        forcePin,
        getNowMs()
      );
      if (forcePin) {
        setIsPinnedToBottom(true);
      }
      setFarFromBottom(false);
      setUnseenUpdates(0);
      const nextH = Math.round(after.clientHeight);
      setScrollClientHeight((prev) => (prev === nextH ? prev : nextH));
      scheduleApprovalMeasure();
    },
    [scheduleApprovalMeasure]
  );

  // Hydrate recorded checkpoints for live sessions (graceful no-op on 404/405 legacy bridges)
  useEffect(() => {
    if (
      demoMode ||
      !activeSessionId ||
      activeServer?.connectionState !== 'connected' ||
      checkpointsUnsupported
    ) {
      return;
    }
    void loadCheckpoints(activeServerId, activeSessionId).catch(() => {});
  }, [
    demoMode,
    activeServerId,
    activeSessionId,
    activeServer?.connectionState,
    checkpointsUnsupported,
    loadCheckpoints,
  ]);

  // Start pinned at bottom with a cancellable one-shot initial scroll & reset transient banners on session switch
  useLayoutEffect(() => {
    stickyStateRef.current = createInitialStickyScrollState(true);
    lastTouchYRef.current = null;
    pendingInitialScrollKeyRef.current = key || null;
    seenOptimisticIdsRef.current = new Set(
      displayItems
        .filter((item) => item.kind === 'user_message' && item.id.startsWith('opt_'))
        .map((item) => item.id)
    );
    setIsPinnedToBottom(true);
    setFarFromBottom(false);
    setUnseenUpdates(0);
    setRewindNoticeVisible(false);
    setApprovalPinnedVisible(measureApprovalVisible());
    prevItemCountRef.current = displayItems.length;
    const tail = displayItems[displayItems.length - 1];
    prevTailLenRef.current = tail && 'text' in tail ? tail.text.length : 0;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key]);

  const hasTimelineContent = entries.length > 0;

  // Expose live measured footer dock height as `--composer-height` and follow bottom only while pinned
  useEffect(() => {
    const mainEl = mainRef.current;
    const dockEl = footerDockRef.current;
    const hostEl = viewportHostRef.current;
    const scrollEl = scrollRef.current;
    const contentEl = scrollContentRef.current;
    if (!mainEl || !dockEl) return;
    const syncLayout = () => {
      // Batch DOM reads before writing `--composer-height` / `scrollTop`.
      const dockHeight = Math.round(dockEl.getBoundingClientRect().height);
      const nextWidth = hostEl ? Math.round(hostEl.getBoundingClientRect().width) : null;
      const scroller = scrollRef.current;
      const shouldStick = Boolean(
        scroller && stickyStateRef.current.isPinned && pendingInitialScrollKeyRef.current === null
      );
      const preMetrics = scroller && shouldStick ? readScrollMetrics(scroller) : null;
      mainEl.style.setProperty('--composer-height', `${dockHeight}px`);
      if (nextWidth !== null) {
        setViewportWidth((prev) => (prev === nextWidth ? prev : nextWidth));
      }
      if (!scroller) return;
      if (shouldStick && preMetrics) {
        const needsWrite = getDistanceFromBottom(preMetrics) > SCROLL_POSITION_EPSILON_PX;
        if (needsWrite) {
          scroller.scrollTop = preMetrics.scrollHeight;
        }
        const after = needsWrite
          ? {
              scrollTop: Math.max(0, preMetrics.scrollHeight - preMetrics.clientHeight),
              scrollHeight: preMetrics.scrollHeight,
              clientHeight: preMetrics.clientHeight,
            }
          : preMetrics;
        stickyStateRef.current = recordProgrammaticBottomScroll(
          stickyStateRef.current,
          after,
          needsWrite,
          false,
          getNowMs()
        );
        setFarFromBottom(false);
        setUnseenUpdates(0);
        const nextH = Math.round(after.clientHeight);
        setScrollClientHeight((prev) => (prev === nextH ? prev : nextH));
        scheduleApprovalMeasure();
      } else {
        syncScrollMetrics(pendingInitialScrollKeyRef.current === null);
      }
    };
    syncLayout();
    if (typeof ResizeObserver === 'undefined') return;
    const ro = new ResizeObserver(syncLayout);
    ro.observe(dockEl);
    if (hostEl) ro.observe(hostEl);
    if (scrollEl) ro.observe(scrollEl);
    if (contentEl) ro.observe(contentEl);
    return () => ro.disconnect();
  }, [scheduleApprovalMeasure, syncScrollMetrics, hasTimelineContent]);

  useEffect(() => {
    setApprovalPinnedVisible(measureApprovalVisible());
  }, [activeSessionPerms.length, measureApprovalVisible]);

  const stickyEnabled =
    scrollClientHeight === 0 || scrollClientHeight >= MIN_STICKY_VIEWPORT_HEIGHT_PX;

  useStickyPromptClip(scrollRef, key, turnSections.length, stickyEnabled);

  useLayoutEffect(() => {
    const tail = displayItems[displayItems.length - 1];
    const tailLen = tail && 'text' in tail ? tail.text.length : 0;
    const added = Math.max(0, displayItems.length - prevItemCountRef.current);
    const tailGrew =
      displayItems.length === prevItemCountRef.current && tailLen > prevTailLenRef.current;
    prevItemCountRef.current = displayItems.length;
    prevTailLenRef.current = tailLen;

    const el = scrollRef.current;

    // 1. One-shot initial load/hydration scroll for an opened/switched session (unless user scrolled away first)
    if (pendingInitialScrollKeyRef.current !== null && pendingInitialScrollKeyRef.current === key) {
      if (displayItems.length > 0) {
        pendingInitialScrollKeyRef.current = null;
        for (const item of displayItems) {
          if (item.kind === 'user_message' && item.id.startsWith('opt_')) {
            seenOptimisticIdsRef.current.add(item.id);
          }
        }
        if (localPromptSend && localPromptSend.key === key) {
          lastHandledSendNonceRef.current = localPromptSend.nonce;
        }
        if (el) {
          applyBottomScrollInstant(el, true);
        } else {
          setIsPinnedToBottom(true);
          setFarFromBottom(false);
          setUnseenUpdates(0);
          setApprovalPinnedVisible(measureApprovalVisible());
        }
      }
      return;
    }

    // 2. Explicit local prompt send re-pins and scrolls to bottom (never triggered by hydration or remote/streaming updates)
    let hasNewLocalOptimistic = false;
    for (const item of displayItems) {
      if (item.kind === 'user_message' && item.id.startsWith('opt_')) {
        if (!seenOptimisticIdsRef.current.has(item.id)) {
          hasNewLocalOptimistic = true;
          seenOptimisticIdsRef.current.add(item.id);
        }
      }
    }
    const hasNewLocalSendSignal = Boolean(
      localPromptSend &&
        localPromptSend.key === key &&
        localPromptSend.nonce !== lastHandledSendNonceRef.current
    );
    if (hasNewLocalSendSignal && localPromptSend) {
      lastHandledSendNonceRef.current = localPromptSend.nonce;
    }
    if (hasNewLocalOptimistic || hasNewLocalSendSignal) {
      if (el) {
        applyBottomScrollInstant(el, true);
      } else {
        stickyStateRef.current = {
          ...stickyStateRef.current,
          isPinned: true,
          upwardIntent: false,
        };
        setIsPinnedToBottom(true);
        setFarFromBottom(false);
        setUnseenUpdates(0);
        setApprovalPinnedVisible(measureApprovalVisible());
      }
      return;
    }

    // 3. Sticky-bottom follow while already pinned at the bottom
    if (stickyStateRef.current.isPinned) {
      if (el) {
        applyBottomScrollInstant(el, false);
      }
      return;
    }

    // 4. Unpinned while user reads earlier messages: never snap downward; refresh overflow & unseen badge
    syncScrollMetrics();
    if (added > 0) {
      setUnseenUpdates((n) => n + added);
    } else if (tailGrew) {
      setUnseenUpdates((n) => Math.max(1, n));
    }
  }, [applyBottomScrollInstant, displayItems, entries, key, localPromptSend, measureApprovalVisible, syncScrollMetrics]);

  const cancelPendingInitialScroll = useCallback(() => {
    if (pendingInitialScrollKeyRef.current !== null) {
      pendingInitialScrollKeyRef.current = null;
    }
  }, []);

  const handleUpwardScrollIntent = useCallback(
    (el: HTMLDivElement) => {
      const hadPendingInitial = pendingInitialScrollKeyRef.current !== null;
      cancelPendingInitialScroll();
      const next = markUserUpwardScrollIntent(
        stickyStateRef.current,
        readScrollMetrics(el),
        hadPendingInitial
      );
      stickyStateRef.current = next;
      setIsPinnedToBottom(next.isPinned);
    },
    [cancelPendingInitialScroll]
  );

  const handleDownwardScrollIntent = useCallback((el: HTMLDivElement) => {
    const next = markUserDownwardScrollIntent(stickyStateRef.current, readScrollMetrics(el));
    stickyStateRef.current = next;
    setIsPinnedToBottom(next.isPinned);
    if (next.isPinned) {
      setUnseenUpdates(0);
    }
  }, []);

  const handleWheel = useCallback(
    (e: ReactWheelEvent<HTMLDivElement>) => {
      const el = scrollRef.current;
      if (!el) return;
      if (e.deltaY < 0) {
        handleUpwardScrollIntent(el);
      } else if (e.deltaY > 0) {
        handleDownwardScrollIntent(el);
      }
    },
    [handleDownwardScrollIntent, handleUpwardScrollIntent]
  );

  const handlePointerDown = useCallback((e: ReactPointerEvent<HTMLDivElement>) => {
    const el = scrollRef.current;
    if (!el) return;
    const rect = el.getBoundingClientRect();
    const hasGutterScrollbar = el.offsetWidth > el.clientWidth;
    const onVerticalScrollbar =
      hasGutterScrollbar &&
      rect.width > 0 &&
      (e.clientX >= rect.left + el.clientWidth || e.clientX <= rect.left);
    if (onVerticalScrollbar) {
      stickyStateRef.current = clearPendingProgrammaticScroll(stickyStateRef.current);
    }
  }, []);

  const handleTouchStart = useCallback((e: ReactTouchEvent<HTMLDivElement>) => {
    if (e.touches.length > 0) {
      lastTouchYRef.current = e.touches[0].clientY;
    }
  }, []);

  const handleTouchMove = useCallback(
    (e: ReactTouchEvent<HTMLDivElement>) => {
      const el = scrollRef.current;
      if (!el || e.touches.length === 0) return;
      const currentY = e.touches[0].clientY;
      const prevY = lastTouchYRef.current;
      lastTouchYRef.current = currentY;
      if (prevY === null) return;
      // Dragging a finger downward pulls older content into view (scrolls upward).
      if (currentY > prevY + TOUCH_DIRECTION_SLOP_PX) {
        handleUpwardScrollIntent(el);
      } else if (currentY < prevY - TOUCH_DIRECTION_SLOP_PX) {
        handleDownwardScrollIntent(el);
      }
    },
    [handleDownwardScrollIntent, handleUpwardScrollIntent]
  );

  const handleTouchEnd = useCallback(() => {
    lastTouchYRef.current = null;
  }, []);

  const handleKeyDown = useCallback(
    (e: ReactKeyboardEvent<HTMLDivElement>) => {
      if (e.altKey || isEditableEventTarget(e.target)) return;
      const el = scrollRef.current;
      if (!el) return;
      if (
        e.key === 'ArrowUp' ||
        e.key === 'PageUp' ||
        e.key === 'Home' ||
        (e.key === ' ' && e.shiftKey)
      ) {
        handleUpwardScrollIntent(el);
      } else if (
        e.key === 'ArrowDown' ||
        e.key === 'PageDown' ||
        e.key === 'End' ||
        (e.key === ' ' && !e.shiftKey)
      ) {
        handleDownwardScrollIntent(el);
      }
    },
    [handleDownwardScrollIntent, handleUpwardScrollIntent]
  );

  const handleScroll = useCallback(() => {
    const el = scrollRef.current;
    if (!el) return;
    const metrics = readScrollMetrics(el);
    const hadPendingInitial = pendingInitialScrollKeyRef.current !== null;
    const baseState = hadPendingInitial
      ? { ...stickyStateRef.current, lastMetrics: null }
      : stickyStateRef.current;
    const { nextState, wasProgrammatic } = reconcileScrollEvent(baseState, metrics, getNowMs());
    stickyStateRef.current = nextState;
    if (!wasProgrammatic && canScrollVertically(metrics)) {
      cancelPendingInitialScroll();
    }
    setIsPinnedToBottom(nextState.isPinned);
    const distanceFromBottom = getDistanceFromBottom(metrics);
    setFarFromBottom(distanceFromBottom >= JUMP_PILL_MIN_SCROLL_DISTANCE_PX);
    const nextH = Math.round(metrics.clientHeight);
    setScrollClientHeight((prev) => (prev === nextH ? prev : nextH));
    setApprovalPinnedVisible(measureApprovalVisible());
    if (nextState.isPinned && isAtStickyBottom(metrics)) {
      setUnseenUpdates(0);
    }
  }, [cancelPendingInitialScroll, measureApprovalVisible]);

  const scrollToBottom = useCallback(() => {
    cancelPendingInitialScroll();
    const el = scrollRef.current;
    if (el) {
      applyBottomScrollInstant(el, true);
      return;
    }
    stickyStateRef.current = {
      ...stickyStateRef.current,
      isPinned: true,
      upwardIntent: false,
    };
    setIsPinnedToBottom(true);
    setFarFromBottom(false);
    setUnseenUpdates(0);
  }, [applyBottomScrollInstant, cancelPendingInitialScroll]);

  const jumpToApproval = useCallback(() => {
    scrollToBottom();
    const stackEl = approvalHostRef.current?.querySelector<HTMLElement>('[data-approval-stack]');
    stackEl?.scrollIntoView?.({ block: 'nearest', behavior: 'auto' });
  }, [scrollToBottom]);

  // Stabilized callbacks preserving React.memo across streaming updates
  const handlePreviewAttachment = useCallback(
    (att: AttachmentSummary) => {
      setPreviewAttachment({
        filename: att.filename,
        url: att.local_preview_url,
        mimeType: att.mime_type,
        size: att.size,
      });
    },
    [setPreviewAttachment]
  );

  const handleRewind = useCallback(
    (seq: number) => {
      void rewindSession(seq).then((ok) => {
        if (ok) setRewindNoticeVisible(true);
      });
    },
    [rewindSession]
  );

  const handleEditAndResend = useCallback(
    (seq: number, nextText: string) => {
      void rewindSession(seq, nextText).then((ok) => {
        if (ok) setRewindNoticeVisible(true);
      });
    },
    [rewindSession]
  );

  const handleFork = useCallback(
    (seq: number) => {
      void forkSession({ upToSeq: seq });
    },
    [forkSession]
  );

  const handleAllowAllInSession = useCallback(
    (perm: PendingPermission) => allowAllInSession(perm.server_id, perm.session_id),
    [allowAllInSession]
  );

  const handleLoadCheckpointDiff = useCallback(
    (turnId: string) => getCheckpointDiff(turnId),
    [getCheckpointDiff]
  );

  const handleRestoreCheckpoint = useCallback(
    (turnId: string) => restoreCheckpoint(turnId),
    [restoreCheckpoint]
  );

  const needsAuth = activeServer?.info?.auth_status === 'unauthenticated';
  const agyStarting =
    activeServer?.connectionState === 'connected' && activeServer?.info?.agy_ready === false;
  const remoteAuthError =
    activeServer?.connectionState === 'auth_error' && !activeServer.isLocal;
  const proxyPendingReload = Boolean(activeServer?.proxyStatus?.reload_pending);
  const hasPendingApproval = activeSessionPerms.length > 0;
  const showApprovalJump = hasPendingApproval && !approvalPinnedVisible;
  const showJumpPill =
    !isPinnedToBottom && farFromBottom && Boolean(activeSession) && entries.length > 0;
  const isCompactScrollViewport = !stickyEnabled;

  return (
    <main
      ref={mainRef}
      className="relative flex min-h-0 min-w-0 flex-1 flex-col bg-[var(--bg-canvas)]"
    >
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
                <span>返回 {parentBreadcrumb.title || '上一级'}</span>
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
              title={activeProject?.path || activeSession?.cwd || '无项目'}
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
                  <span>无项目</span>
                </>
              )}
            </span>
          </div>
        </div>
      )}

      {/* Non-blocking ACP cold-start banner (agy_ready === false) */}
      {agyStarting && (
        <div
          role="status"
          data-testid="agy-starting-banner"
          className="flex items-center gap-2 border-b border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] px-5 py-2 text-[12px] text-[var(--ink-secondary)]"
        >
          <Loader2 className="h-3.5 w-3.5 shrink-0 animate-spin text-[var(--accent)]" />
          <span>正在连接 agy 运行时…</span>
        </div>
      )}

      {/* Remote Bridge Token Rotation / Auth Error Banner */}
      {remoteAuthError && (
        <div
          role="alert"
          data-testid="remote-auth-error-banner"
          className="flex items-center justify-between gap-3 border-b border-[var(--warn)]/25 bg-[var(--warn-soft)] px-5 py-2 text-[12.5px] text-[var(--ink-primary)]"
        >
          <div className="flex items-center gap-2">
            <KeyRound className="h-4 w-4 shrink-0 text-[var(--warn)]" />
            <span>{activeServer?.error || '认证令牌已轮换，请重新配对'}</span>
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

      {/* Relative timeline viewport host (anchors find bar, outline rail, and jump pill cleanly above dock) */}
      <div ref={viewportHostRef} className="relative flex min-h-0 flex-1 flex-col">
        <ConversationFindBar
          containerRef={scrollRef}
          sessionId={activeSessionId}
          contentVersion={findContentVersion}
        />
        <TurnOutlineRail
          turns={outlineTurns}
          scrollContainerRef={scrollRef}
          viewportWidth={viewportWidth}
        />
        <div
          ref={scrollRef}
          onScroll={handleScroll}
          onWheel={handleWheel}
          onPointerDown={handlePointerDown}
          onTouchStart={handleTouchStart}
          onTouchMove={handleTouchMove}
          onTouchEnd={handleTouchEnd}
          onTouchCancel={handleTouchEnd}
          onKeyDown={handleKeyDown}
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
                输入内容直接开始，或使用{' '}
                <code className="rounded-md bg-[var(--bg-surface-subtle)] px-1.5 py-0.5 font-mono text-[11.5px]">
                  /btw
                </code>{' '}
                随时侧边提问。
              </p>
            </div>
          ) : (
            <div ref={scrollContentRef} className="mx-auto max-w-[740px] space-y-2 pb-4">
              {turnSections.map((section, turnIdx) => {
                const checkpoint = section.turnId
                  ? checkpointByTurnId.get(section.turnId) ?? null
                  : null;
                const renderStandaloneCheckpoint =
                  Boolean(checkpoint) && !section.checkpointTargetKey;
                const enableSticky =
                  stickyEnabled && Boolean(section.userEntry) && section.bodyEntries.length > 0;
                const isTrailingTurn = turnIdx === turnSections.length - 1;
                const hasStreamingEntry = section.bodyEntries.some((entry) =>
                  entry.type === 'single'
                    ? Boolean('isStreaming' in entry.item && entry.item.isStreaming)
                    : entry.isActive
                );
                const isCompletedTurn = !isTrailingTurn && !hasStreamingEntry;

                return (
                  <section
                    key={section.turnKey}
                    data-turn-section=""
                    data-turn-key={section.turnKey}
                    data-turn-id={section.turnId || undefined}
                    data-turn-completed={isCompletedTurn ? 'true' : undefined}
                    className={isCompletedTurn && !enableSticky ? 'tern-turn-cv space-y-1' : 'space-y-1'}
                  >
                    {section.userEntry && (
                      <div
                        data-find-item=""
                        data-sticky-prompt={enableSticky ? '' : undefined}
                        className={enableSticky ? 'tern-sticky-prompt' : undefined}
                      >
                        <TimelineEntryView
                          entry={section.userEntry}
                          onPreviewAttachment={handlePreviewAttachment}
                          onOpenFileLink={openFileLink}
                          onRewind={handleRewind}
                          onEditAndResend={handleEditAndResend}
                          onFork={handleFork}
                        />
                      </div>
                    )}
                    {section.bodyEntries.length > 0 && (
                      <div
                        data-sticky-body={enableSticky ? '' : undefined}
                        className={
                          enableSticky
                            ? isCompletedTurn
                              ? 'tern-sticky-body tern-turn-cv space-y-1.5'
                              : 'tern-sticky-body space-y-1.5'
                            : 'space-y-1.5'
                        }
                      >
                        {section.bodyEntries.map((entry) => {
                          const attachCheckpoint =
                            checkpoint && entry.stableKey === section.checkpointTargetKey
                              ? checkpoint
                              : null;
                          return (
                            <div key={entry.stableKey} data-find-item="">
                              <TimelineEntryView
                                entry={entry}
                                checkpoint={attachCheckpoint}
                                isSessionActive={isSessionActive}
                                onPreviewAttachment={handlePreviewAttachment}
                                onOpenFileLink={openFileLink}
                                onRewind={handleRewind}
                                onEditAndResend={handleEditAndResend}
                                onFork={handleFork}
                                onLoadCheckpointDiff={handleLoadCheckpointDiff}
                                onRestoreCheckpoint={handleRestoreCheckpoint}
                              />
                            </div>
                          );
                        })}
                        {renderStandaloneCheckpoint && checkpoint && (
                          <CheckpointTurnFooter
                            checkpoint={checkpoint}
                            isSessionActive={isSessionActive}
                            onLoadCheckpointDiff={handleLoadCheckpointDiff}
                            onRestoreCheckpoint={handleRestoreCheckpoint}
                          />
                        )}
                      </div>
                    )}
                  </section>
                );
              })}
            </div>
          )}
        </div>

        {/* Dynamic Jump-to-bottom / Jump-to-approval pill (adapted from Hermes scroll-to-bottom-button.tsx, MIT) */}
        {showJumpPill && (
          <div
            data-find-ignore="true"
            className={`pointer-events-none absolute z-20 ${
              isCompactScrollViewport ? 'right-4 bottom-2' : 'bottom-3 left-1/2 -translate-x-1/2'
            }`}
          >
            {showApprovalJump ? (
              <button
                type="button"
                data-testid="jump-to-approval-pill"
                onClick={jumpToApproval}
                className="pointer-events-auto inline-flex items-center gap-1.5 rounded-full border border-[var(--accent)] bg-[var(--bg-surface)] px-3.5 py-1 text-[11.5px] font-semibold text-[var(--accent-ink)] shadow-[var(--shadow-popover)] ring-2 ring-[var(--accent-soft)] transition hover:bg-[var(--accent-soft)]"
              >
                <ShieldAlert className="h-3.5 w-3.5 text-[var(--accent)]" />
                <span>跳至待审批</span>
                {activeSessionPerms.length > 1 && (
                  <span className="rounded-full bg-[var(--accent-soft)] px-1.5 py-px font-mono text-[10px] tabular-nums">
                    {activeSessionPerms.length}
                  </span>
                )}
              </button>
            ) : (
              <button
                type="button"
                data-testid="scroll-to-bottom-pill"
                onClick={scrollToBottom}
                className="pointer-events-auto inline-flex items-center gap-1.5 rounded-full border border-[var(--border-card)] bg-[var(--bg-surface)] px-3 py-1 text-[11.5px] font-medium text-[var(--ink-primary)] shadow-[var(--shadow-popover)] transition hover:bg-[var(--bg-surface-hover)]"
              >
                <ArrowDown className="h-3.5 w-3.5" />
                <span>回到底部</span>
                {unseenUpdates > 0 && (
                  <span
                    data-testid="scroll-unread-count"
                    className="rounded-full bg-[var(--accent-soft)] px-1.5 py-px font-mono text-[10px] font-semibold tabular-nums text-[var(--accent-ink)]"
                  >
                    {unseenUpdates > 99 ? '99+' : unseenUpdates}
                  </span>
                )}
                {unseenUpdates === 0 && isSessionActive && (
                  <span
                    aria-hidden="true"
                    className="h-1.5 w-1.5 rounded-full bg-[var(--accent)] agy-pulse"
                  />
                )}
              </button>
            )}
          </div>
        )}
      </div>

      {/* Subtle conversation-only rewind clarity notice */}
      <div ref={footerDockRef} className="shrink-0">
        {rewindNoticeVisible && (
          <div
            role="status"
            data-testid="rewind-context-notice"
            className="mx-auto mb-2 flex w-full max-w-[740px] items-center justify-between gap-2 px-5"
          >
            <div className="flex min-w-0 flex-1 items-center justify-between gap-2 rounded-xl border border-[var(--border-card)] bg-[var(--bg-surface-subtle)] px-3 py-1.5 text-[11.5px] text-[var(--ink-secondary)]">
              <span className="flex min-w-0 items-center gap-1.5">
                <Info className="h-3.5 w-3.5 shrink-0 text-[var(--ink-muted)]" />
                <span className="truncate">
                  已仅回退对话上下文（约 16k 字符摘要），工作区文件未被还原
                  {checkpoints.length > 0 ? '；如需恢复文件，请使用对应轮次的检查点快照。' : '。'}
                </span>
              </span>
              <button
                type="button"
                aria-label="关闭提示"
                onClick={() => setRewindNoticeVisible(false)}
                className="flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-[var(--ink-faint)] hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
              >
                <X className="h-3 w-3" />
              </button>
            </div>
          </div>
        )}

        {/* Sticky Permission Approval Bar + 2-Layer Codex Composer */}
        <div ref={approvalHostRef} className="px-5">
          <PermissionBar
            permissions={activeSessionPerms}
            sessionId={activeSessionId ?? undefined}
            onRespond={respondPermission}
            onAllowAllInSession={handleAllowAllInSession}
          />
        </div>
        <Composer />
      </div>
    </main>
  );
}
