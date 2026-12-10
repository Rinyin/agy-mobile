import { useCallback, useEffect, useMemo, useRef } from 'react';

/**
 * IME composition keydown guard adapted from generalaction/emdash
 * (`apps/emdash-desktop/src/core/primitives/keybindings/api/chord.ts` @ ba9adf09, Apache-2.0).
 */
export interface ImeKeyLike {
  isComposing?: boolean;
  key?: string;
  keyCode?: number;
  nativeEvent?: {
    isComposing?: boolean;
    key?: string;
    keyCode?: number;
  };
}

export function isImeComposing(
  event: ImeKeyLike,
  composingRef?: { readonly current: boolean }
): boolean {
  return Boolean(
    composingRef?.current ||
      event.isComposing ||
      event.nativeEvent?.isComposing ||
      event.key === 'Process' ||
      event.nativeEvent?.key === 'Process' ||
      event.keyCode === 229 ||
      event.nativeEvent?.keyCode === 229
  );
}

/**
 * Tracks active IME composition across the same-tick `compositionend` -> `keydown(Enter)`
 * ordering emitted by WebView2 and WebKit so confirming a CJK candidate never submits input.
 */
export function useImeComposition() {
  const composingRef = useRef(false);
  const resetTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const clearResetTimer = useCallback(() => {
    if (resetTimerRef.current !== null) {
      clearTimeout(resetTimerRef.current);
      resetTimerRef.current = null;
    }
  }, []);

  useEffect(() => clearResetTimer, [clearResetTimer]);

  const onCompositionStart = useCallback(() => {
    clearResetTimer();
    composingRef.current = true;
  }, [clearResetTimer]);

  const onCompositionEnd = useCallback(() => {
    clearResetTimer();
    resetTimerRef.current = setTimeout(() => {
      resetTimerRef.current = null;
      composingRef.current = false;
    }, 0);
  }, [clearResetTimer]);

  const isComposing = useCallback(
    (event: ImeKeyLike) => isImeComposing(event, composingRef),
    []
  );

  const compositionProps = useMemo(
    () => ({ onCompositionStart, onCompositionEnd }),
    [onCompositionStart, onCompositionEnd]
  );

  return { composingRef, compositionProps, isComposing };
}
