import { useEffect, type RefObject } from 'react';

/**
 * Sticky user-prompt header clipping observer adapted from NousResearch/hermes-agent
 * (`apps/desktop/src/components/assistant-ui/thread/use-sticky-prompt-clip.ts` @ 2c696ead, MIT).
 * Writes non-inherited `@property` numeric vars (`--sticky-prompt-clip`, `--sticky-prompt-edge`)
 * to prevent Blink/WebView2 descendant style-recalc cascades, and clears sticking cleanly on
 * compact transcript viewports (`< 280px` tall).
 */

export const MIN_EDGE_VISIBLE_PX = 144;
export const MIN_STICKY_VIEWPORT_HEIGHT_PX = 280;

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
  const isPinned = promptRect.top <= containerRect.top + 4 && overlap > 0;
  return {
    clipPx: isPinned ? overlap : 0,
    showEdge: isPinned && unobscuredHeight >= MIN_EDGE_VISIBLE_PX,
  };
}

function clearStickyState(container: HTMLElement): void {
  const sections = container.querySelectorAll<HTMLElement>('[data-turn-section]');
  for (const section of sections) {
    const promptEl = section.querySelector<HTMLElement>('[data-sticky-prompt]');
    const bodyEl = section.querySelector<HTMLElement>('[data-sticky-body]');
    if (bodyEl) {
      bodyEl.style.setProperty('--sticky-prompt-clip', '0');
      bodyEl.style.setProperty('--sticky-prompt-edge', '0');
    }
    if (promptEl) {
      promptEl.dataset.stuck = 'false';
    }
  }
}

export function useStickyPromptClip(
  scrollRef: RefObject<HTMLElement | null>,
  scopeKey: string,
  turnCount: number,
  enabled = true
): void {
  useEffect(() => {
    const container = scrollRef.current;
    if (!container || turnCount === 0) return;

    if (!enabled) {
      clearStickyState(container);
      return;
    }

    let rafId: number | null = null;

    const update = () => {
      rafId = null;
      const containerRect = container.getBoundingClientRect();
      if (containerRect.height > 0 && containerRect.height < MIN_STICKY_VIEWPORT_HEIGHT_PX) {
        clearStickyState(container);
        return;
      }

      const sections = container.querySelectorAll<HTMLElement>('[data-turn-section]');
      for (const section of sections) {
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

    let ro: ResizeObserver | null = null;
    if (typeof ResizeObserver !== 'undefined') {
      ro = new ResizeObserver(scheduleUpdate);
      ro.observe(container);
      const contentRoot = container.firstElementChild;
      if (contentRoot instanceof HTMLElement) {
        ro.observe(contentRoot);
      }
    }

    container.addEventListener('scroll', scheduleUpdate, { passive: true });
    // Compute immediately so initial/programmatic scroll positions paint with accurate stuck state.
    update();

    return () => {
      container.removeEventListener('scroll', scheduleUpdate);
      if (rafId !== null) cancelAnimationFrame(rafId);
      ro?.disconnect();
    };
  }, [scrollRef, scopeKey, turnCount, enabled]);
}
