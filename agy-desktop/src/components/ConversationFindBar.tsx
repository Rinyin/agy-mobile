import { useCallback, useEffect, useRef, useState, type KeyboardEvent, type RefObject } from 'react';
import { ChevronDown, ChevronUp, Search, X } from 'lucide-react';
import { isImeComposing, useImeComposition } from '../lib/ime';

export const OPEN_FIND_EVENT = 'tern:open-find';
const MAX_FIND_MATCHES = 500;
const HIGHLIGHT_ALL_KEY = 'tern-find';
const HIGHLIGHT_ACTIVE_KEY = 'tern-find-active';

interface FindMatch {
  node: Text;
  start: number;
  end: number;
  anchorEl: HTMLElement | null;
}

interface ConversationFindBarProps {
  containerRef: RefObject<HTMLElement | null>;
  sessionId: string | null;
  contentVersion: number;
}

type HighlightRegistryLike = {
  set: (key: string, value: unknown) => void;
  delete: (key: string) => boolean;
};

function getHighlightRegistry(): HighlightRegistryLike | null {
  if (typeof CSS === 'undefined') return null;
  const cssWithHighlights = CSS as unknown as { highlights?: HighlightRegistryLike };
  return cssWithHighlights.highlights ?? null;
}

function clearCssHighlights(): void {
  const registry = getHighlightRegistry();
  if (!registry) return;
  try {
    registry.delete(HIGHLIGHT_ALL_KEY);
    registry.delete(HIGHLIGHT_ACTIVE_KEY);
  } catch {
    // Ignore unsupported CSS Custom Highlight cleanup errors.
  }
}

function collectTextMatches(root: HTMLElement, rawQuery: string): FindMatch[] {
  const needle = rawQuery.toLowerCase();
  if (!needle) return [];

  const matches: FindMatch[] = [];
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      const parent = node.parentElement;
      if (!parent) return NodeFilter.FILTER_REJECT;
      const tag = parent.tagName;
      if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'NOSCRIPT') {
        return NodeFilter.FILTER_REJECT;
      }
      if (parent.closest('[data-find-ignore="true"]')) {
        return NodeFilter.FILTER_REJECT;
      }
      return node.nodeValue ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_SKIP;
    },
  });

  let current = walker.nextNode();
  while (current && matches.length < MAX_FIND_MATCHES) {
    const textNode = current as Text;
    const haystack = (textNode.nodeValue ?? '').toLowerCase();
    let offset = 0;
    while (offset <= haystack.length - needle.length && matches.length < MAX_FIND_MATCHES) {
      const idx = haystack.indexOf(needle, offset);
      if (idx === -1) break;
      const parentEl = textNode.parentElement;
      const anchorEl =
        parentEl?.closest<HTMLElement>('[data-find-item], [data-turn-section]') ?? parentEl;
      matches.push({ node: textNode, start: idx, end: idx + needle.length, anchorEl });
      offset = idx + needle.length;
    }
    current = walker.nextNode();
  }

  return matches;
}

/**
 * Floating IME-safe in-conversation search pill.
 * Uses the CSS Custom Highlight API when available plus a non-invasive
 * `data-find-active` ring fallback so React-managed Markdown DOM nodes are never mutated.
 */
export function ConversationFindBar({
  containerRef,
  sessionId,
  contentVersion,
}: ConversationFindBarProps) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const [matchCount, setMatchCount] = useState(0);
  const [activeIndex, setActiveIndex] = useState(0);

  const inputRef = useRef<HTMLInputElement>(null);
  const matchesRef = useRef<FindMatch[]>([]);
  const activeAnchorRef = useRef<HTMLElement | null>(null);
  const ime = useImeComposition();

  const clearActiveAnchor = useCallback(() => {
    if (activeAnchorRef.current) {
      activeAnchorRef.current.removeAttribute('data-find-active');
      activeAnchorRef.current = null;
    }
  }, []);

  const applyHighlights = useCallback(
    (matches: readonly FindMatch[], index: number, shouldScroll: boolean) => {
      clearActiveAnchor();
      clearCssHighlights();
      if (matches.length === 0) return;

      const safeIdx = ((index % matches.length) + matches.length) % matches.length;
      const activeMatch = matches[safeIdx];

      const registry = getHighlightRegistry();
      const HighlightCtor = (
        globalThis as unknown as { Highlight?: new (...ranges: Range[]) => unknown }
      ).Highlight;
      if (registry && HighlightCtor && typeof document.createRange === 'function') {
        try {
          const allRanges: Range[] = [];
          for (const m of matches) {
            const range = document.createRange();
            range.setStart(m.node, m.start);
            range.setEnd(m.node, m.end);
            allRanges.push(range);
          }
          registry.set(HIGHLIGHT_ALL_KEY, new HighlightCtor(...allRanges));
          const activeRange = allRanges[safeIdx];
          if (activeRange) {
            registry.set(HIGHLIGHT_ACTIVE_KEY, new HighlightCtor(activeRange));
          }
        } catch {
          clearCssHighlights();
        }
      }

      if (activeMatch.anchorEl) {
        activeMatch.anchorEl.setAttribute('data-find-active', 'true');
        activeAnchorRef.current = activeMatch.anchorEl;
        if (shouldScroll) {
          const scrollTarget = activeMatch.anchorEl.hasAttribute('data-sticky-prompt')
            ? activeMatch.anchorEl.closest<HTMLElement>('[data-turn-section]') ?? activeMatch.anchorEl
            : activeMatch.anchorEl;
          scrollTarget.scrollIntoView?.({ block: 'center', behavior: 'smooth' });
          const scroller = containerRef.current;
          if (scroller && scroller.scrollHeight > scroller.clientHeight) {
            const scrollerRect = scroller.getBoundingClientRect();
            const targetRect = activeMatch.anchorEl.getBoundingClientRect();
            if (targetRect.height > 0 && targetRect.top < scrollerRect.top + 72) {
              const delta = scrollerRect.top + 72 - targetRect.top;
              scroller.scrollTop = Math.max(0, scroller.scrollTop - delta);
            }
          }
        }
      }
    },
    [clearActiveAnchor]
  );

  const closeBar = useCallback(() => {
    setOpen(false);
    matchesRef.current = [];
    setMatchCount(0);
    setActiveIndex(0);
    clearActiveAnchor();
    clearCssHighlights();
  }, [clearActiveAnchor]);

  // Open and focus+select on `tern:open-find` emitted by global Mod+F binding
  useEffect(() => {
    if (!sessionId) return;
    const onOpen = () => {
      setOpen(true);
      requestAnimationFrame(() => {
        inputRef.current?.focus();
        inputRef.current?.select();
      });
    };
    window.addEventListener(OPEN_FIND_EVENT, onOpen);
    return () => window.removeEventListener(OPEN_FIND_EVENT, onOpen);
  }, [sessionId]);

  // Reset when switching or closing active session
  useEffect(() => {
    closeBar();
  }, [sessionId, closeBar]);

  // Cleanup highlights on unmount
  useEffect(() => {
    return () => {
      clearActiveAnchor();
      clearCssHighlights();
    };
  }, [clearActiveAnchor]);

  // Re-index matches when query opens/changes or timeline items update
  const trimmedQuery = query.trim();
  const prevQueryRef = useRef('');
  useEffect(() => {
    if (!open || !trimmedQuery) {
      matchesRef.current = [];
      setMatchCount(0);
      setActiveIndex(0);
      prevQueryRef.current = trimmedQuery;
      clearActiveAnchor();
      clearCssHighlights();
      return;
    }

    const root = containerRef.current;
    if (!root) return;
    const matches = collectTextMatches(root, trimmedQuery);
    matchesRef.current = matches;
    setMatchCount(matches.length);

    const queryChanged = prevQueryRef.current !== trimmedQuery;
    prevQueryRef.current = trimmedQuery;
    const nextIdx =
      matches.length === 0 ? 0 : queryChanged ? 0 : Math.min(activeIndex, matches.length - 1);
    setActiveIndex(nextIdx);
    applyHighlights(matches, nextIdx, queryChanged);
    // Intentionally track `activeIndex` only inside `stepMatch` so background streaming does not hijack scroll.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, trimmedQuery, contentVersion, containerRef, applyHighlights, clearActiveAnchor]);

  const stepMatch = useCallback(
    (delta: -1 | 1) => {
      const matches = matchesRef.current;
      if (matches.length === 0) return;
      const nextIdx = (activeIndex + delta + matches.length) % matches.length;
      setActiveIndex(nextIdx);
      applyHighlights(matches, nextIdx, true);
    },
    [activeIndex, applyHighlights]
  );

  const handleContainerKeyDown = (e: KeyboardEvent<HTMLDivElement>) => {
    if (isImeComposing(e, ime.composingRef)) return;
    if (e.key === 'Escape') {
      e.preventDefault();
      e.stopPropagation();
      e.nativeEvent.stopImmediatePropagation();
      closeBar();
    }
  };

  const handleInputKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (isImeComposing(e, ime.composingRef)) return;
    if (e.key === 'Enter') {
      e.preventDefault();
      e.stopPropagation();
      stepMatch(e.shiftKey ? -1 : 1);
    }
  };

  if (!open || !sessionId) return null;

  const counterLabel =
    !trimmedQuery ? '' : matchCount > 0 ? `${activeIndex + 1} / ${matchCount}` : '0 / 0';

  return (
    <div
      role="search"
      aria-label="Find in conversation"
      data-testid="conversation-find-bar"
      data-find-ignore="true"
      onKeyDown={handleContainerKeyDown}
      className="absolute top-3 right-5 z-30 flex items-center gap-1 rounded-full border border-[var(--border-card)] bg-[var(--bg-surface)]/95 px-2.5 py-1 shadow-[var(--shadow-popover)] backdrop-blur-md"
    >
      <Search className="h-3.5 w-3.5 shrink-0 text-[var(--ink-faint)]" aria-hidden="true" />
      <input
        ref={inputRef}
        type="text"
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        onKeyDown={handleInputKeyDown}
        {...ime.compositionProps}
        placeholder="在当前对话中查找…"
        aria-label="Find in conversation input"
        className="w-40 bg-transparent px-1 text-[12px] text-[var(--ink-primary)] placeholder:text-[var(--ink-faint)] focus:outline-none sm:w-52"
      />
      {counterLabel && (
        <span
          data-testid="conversation-find-count"
          className={`shrink-0 px-1 font-mono text-[11px] tabular-nums ${
            matchCount > 0 ? 'text-[var(--ink-secondary)]' : 'text-[var(--danger)]'
          }`}
        >
          {counterLabel}
        </span>
      )}
      <button
        type="button"
        disabled={matchCount === 0}
        onClick={() => stepMatch(-1)}
        title="上一处 (Shift+Enter)"
        aria-label="Previous match"
        className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-35"
      >
        <ChevronUp className="h-3.5 w-3.5" />
      </button>
      <button
        type="button"
        disabled={matchCount === 0}
        onClick={() => stepMatch(1)}
        title="下一处 (Enter)"
        aria-label="Next match"
        className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)] disabled:opacity-35"
      >
        <ChevronDown className="h-3.5 w-3.5" />
      </button>
      <button
        type="button"
        onClick={closeBar}
        title="关闭查找 (Esc)"
        aria-label="Close find bar"
        className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
      >
        <X className="h-3.5 w-3.5" />
      </button>
    </div>
  );
}
