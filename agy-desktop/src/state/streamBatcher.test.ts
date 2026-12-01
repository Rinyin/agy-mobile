import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { StreamBatcher } from './streamBatcher';

describe('StreamBatcher', () => {
  beforeEach(() => {
    vi.useFakeTimers();
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
      return setTimeout(() => cb(performance.now()), 16) as unknown as number;
    });
    vi.stubGlobal('cancelAnimationFrame', (id: number) => {
      clearTimeout(id as unknown as ReturnType<typeof setTimeout>);
    });
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('coalesces rapid bursts into bounded frame batches', () => {
    const flushes: number[][] = [];
    const batcher = new StreamBatcher<number>((batch) => flushes.push(batch), 30);

    for (let i = 1; i <= 25; i++) {
      batcher.enqueue(i);
    }
    expect(flushes).toHaveLength(0);
    expect(batcher.pendingCount).toBe(25);

    vi.advanceTimersByTime(20);
    expect(flushes).toHaveLength(1);
    expect(flushes[0]).toHaveLength(25);
    expect(batcher.pendingCount).toBe(0);

    // Enqueue immediately after flush -> throttled until ~30ms window
    batcher.enqueue(26);
    batcher.enqueue(27);
    vi.advanceTimersByTime(10);
    expect(flushes).toHaveLength(1);

    vi.advanceTimersByTime(45);
    expect(flushes).toHaveLength(2);
    expect(flushes[1]).toEqual([26, 27]);
  });

  it('supports immediate flushNow and clear', () => {
    const flushes: string[][] = [];
    const batcher = new StreamBatcher<string>((b) => flushes.push(b), 30);
    batcher.enqueueMany(['a', 'b']);
    batcher.flushNow();
    expect(flushes).toEqual([['a', 'b']]);

    batcher.enqueue('c');
    batcher.clear();
    vi.advanceTimersByTime(100);
    expect(flushes).toHaveLength(1);
  });
});
