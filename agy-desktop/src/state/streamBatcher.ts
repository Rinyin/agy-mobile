/**
 * Coalesces high-frequency streaming WebSocket frames (~30ms / rAF cadence)
 * so rapid token bursts never trigger per-token React re-renders.
 */
export class StreamBatcher<T> {
  private queue: T[] = [];
  private rafId: number | null = null;
  private timerId: ReturnType<typeof setTimeout> | null = null;
  private lastFlushAt = -Infinity;
  private readonly minIntervalMs: number;
  private readonly onFlush: (batch: T[]) => void;

  constructor(onFlush: (batch: T[]) => void, minIntervalMs = 30) {
    this.onFlush = onFlush;
    this.minIntervalMs = minIntervalMs;
  }

  enqueue(item: T): void {
    this.queue.push(item);
    this.schedule();
  }

  enqueueMany(items: T[]): void {
    if (items.length === 0) return;
    this.queue.push(...items);
    this.schedule();
  }

  flushNow(): void {
    this.cancelScheduled();
    if (this.queue.length === 0) return;
    const batch = this.queue;
    this.queue = [];
    this.lastFlushAt = nowMs();
    this.onFlush(batch);
  }

  clear(): void {
    this.cancelScheduled();
    this.queue = [];
  }

  get pendingCount(): number {
    return this.queue.length;
  }

  private schedule(): void {
    if (this.rafId !== null || this.timerId !== null) return;
    const elapsed = nowMs() - this.lastFlushAt;
    const remaining = Math.max(0, this.minIntervalMs - elapsed);

    const runOnFrame = () => {
      this.timerId = null;
      if (typeof requestAnimationFrame === 'function') {
        this.rafId = requestAnimationFrame(() => {
          this.rafId = null;
          this.flushNow();
        });
      } else {
        this.flushNow();
      }
    };

    if (remaining > 2) {
      this.timerId = setTimeout(runOnFrame, remaining);
    } else {
      runOnFrame();
    }
  }

  private cancelScheduled(): void {
    if (this.rafId !== null && typeof cancelAnimationFrame === 'function') {
      cancelAnimationFrame(this.rafId);
      this.rafId = null;
    }
    if (this.timerId !== null) {
      clearTimeout(this.timerId);
      this.timerId = null;
    }
  }
}

function nowMs(): number {
  return typeof performance !== 'undefined' && typeof performance.now === 'function'
    ? performance.now()
    : Date.now();
}
