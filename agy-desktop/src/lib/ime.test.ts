import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { isImeComposing, useImeComposition } from './ime';

describe('ime helpers', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it('detects composition flags across synthetic events, native events, Process key, keyCode 229, and ref', () => {
    expect(isImeComposing({ key: 'Enter', keyCode: 13 })).toBe(false);
    expect(isImeComposing({ isComposing: true, key: 'Enter' })).toBe(true);
    expect(isImeComposing({ nativeEvent: { isComposing: true } })).toBe(true);
    expect(isImeComposing({ key: 'Process' })).toBe(true);
    expect(isImeComposing({ nativeEvent: { key: 'Process' } })).toBe(true);
    expect(isImeComposing({ keyCode: 229 })).toBe(true);
    expect(isImeComposing({ nativeEvent: { keyCode: 229 } })).toBe(true);
    expect(isImeComposing({ key: 'Enter' }, { current: true })).toBe(true);
    expect(isImeComposing({ key: 'Enter' }, { current: false })).toBe(false);
  });

  it('guards same-tick keydown immediately following compositionend and resets on next tick', () => {
    vi.useFakeTimers();
    const { result } = renderHook(() => useImeComposition());

    expect(result.current.isComposing({ key: 'Enter' })).toBe(false);

    act(() => {
      result.current.compositionProps.onCompositionStart();
    });
    expect(result.current.isComposing({ key: 'Enter' })).toBe(true);

    act(() => {
      result.current.compositionProps.onCompositionEnd();
    });
    // WebView2/WebKit may emit Enter synchronously in the same tick right after compositionend
    expect(result.current.isComposing({ key: 'Enter' })).toBe(true);

    act(() => {
      vi.runAllTimers();
    });
    expect(result.current.isComposing({ key: 'Enter' })).toBe(false);

    // Starting a new composition before the deferred reset fires keeps composing active
    act(() => {
      result.current.compositionProps.onCompositionStart();
      result.current.compositionProps.onCompositionEnd();
      result.current.compositionProps.onCompositionStart();
      vi.runAllTimers();
    });
    expect(result.current.isComposing({ key: 'Enter' })).toBe(true);
  });
});
