import { memo } from 'react';

/**
 * Compact tabular diff stat indicator adapted from pingdotgg/t3code
 * (`apps/web/src/components/chat/DiffStatLabel.tsx` @ 37abfb40, MIT).
 */

const COMPACT_FMT = new Intl.NumberFormat('en-US', {
  notation: 'compact',
  maximumFractionDigits: 1,
});

export function formatCompactDiffCount(value: number): string {
  const safe = Math.max(0, Math.round(Number.isFinite(value) ? value : 0));
  if (safe < 1000) return String(safe);
  return COMPACT_FMT.format(safe).toLowerCase();
}

export interface DiffStatLabelProps {
  additions: number;
  deletions: number;
  filesChanged?: number;
  className?: string;
}

export const DiffStatLabel = memo(function DiffStatLabel({
  additions,
  deletions,
  filesChanged,
  className = '',
}: DiffStatLabelProps) {
  const safeAdd = Math.max(0, Math.round(additions || 0));
  const safeDel = Math.max(0, Math.round(deletions || 0));
  const hasFiles = typeof filesChanged === 'number' && filesChanged >= 0;
  const ariaLabel = hasFiles
    ? `+${safeAdd} additions, -${safeDel} deletions across ${filesChanged} ${filesChanged === 1 ? 'file' : 'files'}`
    : `+${safeAdd} additions, -${safeDel} deletions`;

  return (
    <span
      aria-label={ariaLabel}
      className={`inline-flex items-center gap-1.5 font-mono text-[10.5px] tabular-nums leading-none ${className}`}
    >
      <span className="font-medium text-[var(--diff-add-ink)]">
        +{formatCompactDiffCount(safeAdd)}
      </span>
      <span className="font-medium text-[var(--diff-del-ink)]">
        -{formatCompactDiffCount(safeDel)}
      </span>
      {hasFiles && (
        <span className="text-[var(--ink-faint)]">
          · {filesChanged} 文件
        </span>
      )}
    </span>
  );
});
