import { memo, useCallback, useEffect, useState, type RefObject } from 'react';
import type { CheckpointInfo } from '../types/models';
import { DiffStatLabel } from './DiffStatLabel';

export const MIN_OUTLINE_TURNS = 3;
export const MIN_OUTLINE_CANVAS_WIDTH = 680;

export interface TurnOutlineItem {
  turnKey: string;
  label: string;
  hasError: boolean;
  checkpoint?: CheckpointInfo | null;
}

interface TurnOutlineRailProps {
  turns: readonly TurnOutlineItem[];
  scrollContainerRef: RefObject<HTMLElement | null>;
  viewportWidth: number;
}

/**
 * Ultra-subtle hairline vertical tick rail anchored to the right edge of ChatCanvas.
 * Stays hidden on short threads (< 3 turns) or compact canvas widths (< 680px).
 */
export const TurnOutlineRail = memo(function TurnOutlineRail({
  turns,
  scrollContainerRef,
  viewportWidth,
}: TurnOutlineRailProps) {
  const [activeKey, setActiveKey] = useState<string>('');
  const [hoveredKey, setHoveredKey] = useState<string | null>(null);

  const shouldRender =
    turns.length >= MIN_OUTLINE_TURNS &&
    (viewportWidth === 0 || viewportWidth >= MIN_OUTLINE_CANVAS_WIDTH);

  useEffect(() => {
    if (!shouldRender) return;
    const scroller = scrollContainerRef.current;
    if (!scroller) return;

    let rafId: number | null = null;
    const syncActiveTurn = () => {
      rafId = null;
      const sections = scroller.querySelectorAll<HTMLElement>('[data-turn-section]');
      if (sections.length === 0) return;
      const containerTop = scroller.getBoundingClientRect().top;
      let nextKey = sections[0].getAttribute('data-turn-key') ?? turns[0]?.turnKey ?? '';
      for (let i = 0; i < sections.length; i += 1) {
        const el = sections[i];
        const relTop = el.getBoundingClientRect().top - containerTop;
        if (relTop <= 96) {
          nextKey = el.getAttribute('data-turn-key') ?? turns[i]?.turnKey ?? nextKey;
        } else {
          break;
        }
      }
      setActiveKey((prev) => (prev === nextKey ? prev : nextKey));
    };

    const onScroll = () => {
      if (rafId !== null) return;
      rafId = requestAnimationFrame(syncActiveTurn);
    };

    syncActiveTurn();
    scroller.addEventListener('scroll', onScroll, { passive: true });
    return () => {
      scroller.removeEventListener('scroll', onScroll);
      if (rafId !== null) cancelAnimationFrame(rafId);
    };
  }, [shouldRender, scrollContainerRef, turns]);

  const jumpToTurn = useCallback(
    (turnKey: string, index: number) => {
      const scroller = scrollContainerRef.current;
      if (!scroller) return;
      const sections = scroller.querySelectorAll<HTMLElement>('[data-turn-section]');
      let target: HTMLElement | null = null;
      for (const el of sections) {
        if (el.getAttribute('data-turn-key') === turnKey) {
          target = el;
          break;
        }
      }
      if (!target) target = sections[index] ?? null;
      if (target) {
        target.scrollIntoView?.({ block: 'start', behavior: 'smooth' });
        setActiveKey(turnKey);
      }
    },
    [scrollContainerRef]
  );

  if (!shouldRender) return null;

  const resolvedActiveKey =
    activeKey && turns.some((t) => t.turnKey === activeKey) ? activeKey : turns[0].turnKey;
  const hoveredIndex = hoveredKey ? turns.findIndex((t) => t.turnKey === hoveredKey) : -1;
  const hoveredTurn = hoveredIndex >= 0 ? turns[hoveredIndex] : null;

  return (
    <nav
      aria-label="Conversation turn outline"
      data-testid="turn-outline-rail"
      data-find-ignore="true"
      className="absolute top-1/2 right-1.5 z-10 flex max-h-[60%] -translate-y-1/2 flex-col items-end"
    >
      {hoveredTurn && (
        <div
          role="tooltip"
          data-testid="turn-outline-tooltip"
          className="pointer-events-none absolute top-1/2 right-7 w-52 -translate-y-1/2 rounded-xl border border-[var(--border-card)] bg-[var(--bg-surface)]/95 px-2.5 py-2 text-left shadow-[var(--shadow-popover)] backdrop-blur-md"
        >
          <div className="mb-0.5 flex items-center justify-between gap-2 text-[10.5px]">
            <span className="font-mono tabular-nums text-[var(--ink-faint)]">
              #{hoveredIndex + 1} / {turns.length}
            </span>
            <div className="flex items-center gap-1.5">
              {hoveredTurn.hasError && (
                <span className="rounded-full bg-[var(--danger-soft)] px-1.5 py-px text-[9.5px] font-medium text-[var(--danger)]">
                  异常
                </span>
              )}
              {hoveredTurn.checkpoint && (
                <DiffStatLabel
                  additions={hoveredTurn.checkpoint.additions}
                  deletions={hoveredTurn.checkpoint.deletions}
                  className="text-[10px]"
                />
              )}
            </div>
          </div>
          <p className="m-0 line-clamp-2 text-[11.5px] leading-snug text-[var(--ink-primary)]">
            {hoveredTurn.label}
          </p>
        </div>
      )}

      <div className="flex flex-col items-end gap-0.5 overflow-y-auto py-1">
        {turns.map((turn, idx) => {
          const isActive = turn.turnKey === resolvedActiveKey;
          const barClass = isActive
            ? turn.hasError
              ? 'h-[2.5px] w-4 bg-[var(--danger)]'
              : 'h-[2.5px] w-4 bg-[var(--ink-primary)]'
            : turn.hasError
              ? 'h-[2px] w-2.5 bg-[var(--danger)]/70 group-hover:w-3.5 group-hover:bg-[var(--danger)]'
              : turn.checkpoint
                ? 'h-[2px] w-2.5 bg-[var(--accent)]/60 group-hover:w-3.5 group-hover:bg-[var(--accent)]'
                : 'h-[1.5px] w-2 bg-[var(--ink-faint)]/45 group-hover:w-3.5 group-hover:bg-[var(--ink-secondary)]';
          return (
            <button
              key={turn.turnKey}
              type="button"
              aria-label={`Jump to turn ${idx + 1}: ${turn.label}`}
              aria-current={isActive ? 'true' : undefined}
              data-testid={`turn-outline-tick-${idx}`}
              onClick={() => jumpToTurn(turn.turnKey, idx)}
              onMouseEnter={() => setHoveredKey(turn.turnKey)}
              onMouseLeave={() => setHoveredKey((prev) => (prev === turn.turnKey ? null : prev))}
              onFocus={() => setHoveredKey(turn.turnKey)}
              onBlur={() => setHoveredKey((prev) => (prev === turn.turnKey ? null : prev))}
              className="group flex h-2.5 w-5 items-center justify-end pr-0.5 focus:outline-none"
            >
              <span className={`block rounded-full transition-all duration-150 ${barClass}`} />
            </button>
          );
        })}
      </div>
    </nav>
  );
});
