import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import type { LucideIcon } from 'lucide-react';

/**
 * Codex-style anchored popover menu rendered in a portal with fixed positioning,
 * so it never gets clipped by scrollable sidebars and auto-flips near screen edges.
 */
export function AnchoredMenu({
  anchor,
  open,
  onClose,
  children,
  width = 232,
  align = 'start',
  placement = 'auto',
  testId,
  ariaLabel,
}: {
  anchor: HTMLElement | null;
  open: boolean;
  onClose: () => void;
  children: ReactNode;
  width?: number;
  align?: 'start' | 'end';
  placement?: 'auto' | 'up' | 'down';
  testId?: string;
  ariaLabel?: string;
}) {
  const menuRef = useRef<HTMLDivElement>(null);
  const [pos, setPos] = useState<{ top: number; left: number } | null>(null);

  useLayoutEffect(() => {
    if (!open || !anchor) {
      setPos(null);
      return;
    }
    const compute = () => {
      const r = anchor.getBoundingClientRect();
      const h = menuRef.current?.offsetHeight ?? 0;
      const vw = window.innerWidth || 1024;
      const vh = window.innerHeight || 768;
      let left = align === 'end' ? r.right - width : r.left;
      left = Math.max(8, Math.min(left, vw - width - 8));
      const spaceBelow = vh - r.bottom;
      const up =
        placement === 'up' ||
        (placement === 'auto' && spaceBelow < h + 12 && r.top > spaceBelow);
      const top = up ? Math.max(8, r.top - h - 6) : Math.max(8, Math.min(r.bottom + 6, vh - h - 8));
      setPos({ top, left });
    };
    compute();
    window.addEventListener('resize', compute);
    window.addEventListener('scroll', compute, true);
    return () => {
      window.removeEventListener('resize', compute);
      window.removeEventListener('scroll', compute, true);
    };
  }, [open, anchor, align, placement, width]);

  useEffect(() => {
    if (!open) return;
    const onDown = (e: MouseEvent) => {
      const t = e.target as Node;
      if (menuRef.current?.contains(t) || anchor?.contains(t)) return;
      onClose();
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open, anchor, onClose]);

  if (!open) return null;

  return createPortal(
    <div
      ref={menuRef}
      role="menu"
      aria-label={ariaLabel}
      data-testid={testId}
      style={{
        position: 'fixed',
        top: pos?.top ?? 0,
        left: pos?.left ?? 0,
        width,
        visibility: pos ? 'visible' : 'hidden',
      }}
      className="z-[80] rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)] p-1.5 text-[var(--ink-primary)] shadow-[var(--shadow-popover)]"
    >
      {children}
    </div>,
    document.body
  );
}

export function MenuItem({
  icon: Icon,
  label,
  hint,
  trailing,
  danger = false,
  onSelect,
  ariaLabel,
}: {
  icon?: LucideIcon;
  label: ReactNode;
  hint?: ReactNode;
  trailing?: ReactNode;
  danger?: boolean;
  onSelect: () => void;
  ariaLabel?: string;
}) {
  return (
    <button
      type="button"
      role="menuitem"
      aria-label={ariaLabel}
      onClick={onSelect}
      className={`flex w-full items-center gap-2.5 rounded-xl px-2.5 py-[7px] text-left text-[12.5px] transition ${
        danger
          ? 'text-[var(--danger)] hover:bg-[var(--danger-soft)]'
          : 'text-[var(--ink-primary)] hover:bg-[var(--bg-surface-hover)]'
      }`}
    >
      {Icon && (
        <Icon
          className={`h-[15px] w-[15px] shrink-0 ${danger ? '' : 'text-[var(--ink-muted)]'}`}
          strokeWidth={1.7}
        />
      )}
      <span className="min-w-0 flex-1">
        <span className="block truncate leading-tight">{label}</span>
        {hint && <span className="block truncate text-[10.5px] leading-tight text-[var(--ink-faint)]">{hint}</span>}
      </span>
      {trailing && <span className="flex shrink-0 items-center gap-1 text-[11px] text-[var(--ink-faint)]">{trailing}</span>}
    </button>
  );
}

export function MenuSeparator() {
  return <div className="my-1.5 border-t border-[var(--border-subtle)]" />;
}

export function MenuLabel({ children }: { children: ReactNode }) {
  return <div className="px-2.5 pb-1 pt-0.5 text-[11px] font-medium text-[var(--ink-faint)]">{children}</div>;
}
