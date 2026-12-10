import { useEffect, type RefObject } from 'react';

/**
 * Sticky user-prompt header clipping observer adapted from NousResearch/hermes-agent
 * (`apps/desktop/src/components/assistant-ui/thread/use-sticky-prompt-clip.ts` @ 2c696ead, MIT).
 * Writes non-inherited `@property` numeric vars (`--sticky-prompt-clip`, `--sticky-prompt-edge`)
 * only to visible turn wrappers to prevent Blink/WebView2 descendant style-recalc cascades.
 */

export const MIN_EDGE_VISIBLE_PX = 144;

export interface VerticalRect {
  top: number;
  bottom: number;
}

export interface StickyClipMetrics {
  clipPx: number;
  showEdge: boolean;
}

export function computeStickyClipMetrics(
  containerRect: VerticalRect,
  promptRect: VerticalRect,
  bodyRect: VerticalRect
): StickyClipMetrics {
  const exclusionBottom = Math.max(containerRect.top, promptRect.bottom);
  const overlap = Math.max(0, Math.round(exclusionBottom - bodyRect.top));
  const unobscuredHeight = containerRect.bottom - exclusionBottom;
  const isPinned = promptRect.top <= containerRect.top + 2 && overlap > 0;
  return {
    clipPx: isPinned ? overlap : 0,
    showEdge: isPinned && unobscuredHeight >= MIN_EDGE_VISIBLE_PX,
  };
}

export function useStickyPromptClip(
  scrollRef: RefObject<HTMLElement | null>,
  scopeKey: string,
  turnCount: number
): void {
  useEffect(() => {
    const container = scrollRef.current;
    if (!container || turnCount === 0) return;

    const visibleTurns = new Set<HTMLElement>();
    let rafId: number | null = null;

    const update = () => {
      rafId = null;
      const containerRect = container.getBoundingClientRect();
      const targets =
        visibleTurns.size > 0
          ? Array.from(visibleTurns)
          : Array.from(container.querySelectorAll<HTMLElement>('[data-turn-section]'));

      for (const section of targets) {
        const promptEl = section.querySelector<HTMLElement>('[data-sticky-prompt]');
        const bodyEl = section.querySelector<HTMLElement>('[data-sticky-body]');
        if (!promptEl || !bodyEl) continue;
        const { clipPx, showEdge } = computeStickyClipMetrics(
          containerRect,
          promptEl.getBoundingClientRect(),
          bodyEl.getBoundingClientRect()
        );
        bodyEl.style.setProperty('--sticky-prompt-clip', String(clipPx));
        bodyEl.style.setProperty('--sticky-prompt-edge', showEdge ? '1' : '0');
        promptEl.dataset.stuck = clipPx > 0 ? 'true' : 'false';
      }
    };

    const scheduleUpdate = () => {
      if (rafId !== null) return;
      rafId = requestAnimationFrame(update);
    };

    let io: IntersectionObserver | null = null;
    if (typeof IntersectionObserver !== 'undefined') {
      io = new IntersectionObserver(
        (entries) => {
          for (const entry of entries) {
            const el = entry.target as HTMLElement;
            if (entry.isIntersecting) visibleTurns.add(el);
            else visibleTurns.delete(el);
          }
          scheduleUpdate();
        },
        { root: container, rootMargin: '80px 0px' }
      );
      for (const section of container.querySelectorAll<HTMLElement>('[data-turn-section]')) {
        io.observe(section);
      }
    }

    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(scheduleUpdate);
      ro.observe(container);
    }

    container.addEventListener('scroll', scheduleUpdate, { passive: true });
    scheduleUpdate();

    return () => {
      container.removeEventListener('scroll', scheduleUpdate);
      if (rafId !== null) cancelAnimationFrame(rafId);
      io?.disconnect();
      ro?.disconnect();
    };
  }, [scrollRef, scopeKey, turnCount]);
}
