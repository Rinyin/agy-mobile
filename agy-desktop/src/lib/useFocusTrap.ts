import { useEffect, type RefObject } from 'react';

const activeTrapStack: HTMLElement[] = [];

const FOCUSABLE_SELECTOR = [
  'a[href]',
  'area[href]',
  'button:not([disabled])',
  'input:not([disabled]):not([type="hidden"])',
  'select:not([disabled])',
  'textarea:not([disabled])',
  'iframe',
  'object',
  'embed',
  '[contenteditable="true"]',
  '[tabindex]:not([tabindex="-1"])',
].join(', ');

function getFocusableElements(container: HTMLElement): HTMLElement[] {
  const nodes = container.querySelectorAll<HTMLElement>(FOCUSABLE_SELECTOR);
  const result: HTMLElement[] = [];
  for (const el of nodes) {
    if (el.hasAttribute('disabled') || el.getAttribute('aria-hidden') === 'true') continue;
    if (el.closest('[hidden], [inert]')) continue;
    if (typeof window !== 'undefined' && typeof window.getComputedStyle === 'function') {
      const style = window.getComputedStyle(el);
      if (style.display === 'none' || style.visibility === 'hidden') continue;
    }
    result.push(el);
  }
  return result;
}

/**
 * Traps keyboard Tab / Shift+Tab focus within a modal dialog while active,
 * focuses the first focusable descendant when focus is not already inside,
 * and restores focus to the triggering element on unmount or deactivation.
 */
export function useFocusTrap(containerRef: RefObject<HTMLElement | null>, active = true): void {
  useEffect(() => {
    if (!active) return;
    const container = containerRef.current;
    if (!container) return;

    activeTrapStack.push(container);

    const previouslyFocused =
      document.activeElement instanceof HTMLElement ? document.activeElement : null;

    if (!container.contains(document.activeElement)) {
      const initial = getFocusableElements(container)[0];
      if (initial) {
        initial.focus({ preventScroll: true });
      } else {
        if (!container.hasAttribute('tabindex')) {
          container.setAttribute('tabindex', '-1');
        }
        container.focus({ preventScroll: true });
      }
    }

    const onKeyDown = (e: KeyboardEvent) => {
      if (e.isComposing || e.keyCode === 229) return;
      if (e.defaultPrevented || e.key !== 'Tab') return;
      if (activeTrapStack[activeTrapStack.length - 1] !== container) return;
      const focusables = getFocusableElements(container);
      if (focusables.length === 0) {
        e.preventDefault();
        container.focus({ preventScroll: true });
        return;
      }
      const first = focusables[0];
      const last = focusables[focusables.length - 1];
      const current = document.activeElement instanceof HTMLElement ? document.activeElement : null;

      if (e.shiftKey) {
        if (!current || current === first || !container.contains(current)) {
          e.preventDefault();
          last.focus();
        }
      } else if (!current || current === last || !container.contains(current)) {
        e.preventDefault();
        first.focus();
      }
    };

    document.addEventListener('keydown', onKeyDown, false);
    return () => {
      document.removeEventListener('keydown', onKeyDown, false);
      const idx = activeTrapStack.lastIndexOf(container);
      if (idx !== -1) activeTrapStack.splice(idx, 1);
      if (previouslyFocused && previouslyFocused.isConnected) {
        previouslyFocused.focus({ preventScroll: true });
      }
    };
  }, [containerRef, active]);
}
