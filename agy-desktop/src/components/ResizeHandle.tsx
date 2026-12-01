import type { MouseEvent as ReactMouseEvent } from 'react';

interface ResizeHandleProps {
  direction: 'horizontal' | 'vertical';
  onDelta: (delta: number) => void;
}

export function ResizeHandle({ direction, onDelta }: ResizeHandleProps) {
  const handleMouseDown = (e: ReactMouseEvent) => {
    e.preventDefault();
    let last = direction === 'horizontal' ? e.clientX : e.clientY;
    const onMove = (ev: MouseEvent) => {
      const next = direction === 'horizontal' ? ev.clientX : ev.clientY;
      const delta = next - last;
      if (delta !== 0) {
        last = next;
        onDelta(delta);
      }
    };
    const onUp = () => {
      window.removeEventListener('mousemove', onMove);
      window.removeEventListener('mouseup', onUp);
      document.body.style.cursor = '';
    };
    document.body.style.cursor = direction === 'horizontal' ? 'col-resize' : 'row-resize';
    window.addEventListener('mousemove', onMove);
    window.addEventListener('mouseup', onUp);
  };

  if (direction === 'vertical') {
    return (
      <div
        role="separator"
        aria-orientation="horizontal"
        onMouseDown={handleMouseDown}
        className="h-1 shrink-0 cursor-row-resize bg-transparent transition-colors hover:bg-[var(--accent)]/40"
      />
    );
  }

  return (
    <div
      role="separator"
      aria-orientation="vertical"
      onMouseDown={handleMouseDown}
      className="w-1 shrink-0 cursor-col-resize bg-transparent transition-colors hover:bg-[var(--accent)]/40"
    />
  );
}
