import { memo, useId } from 'react';

interface BrandMarkProps {
  size?: number;
  className?: string;
  /** `tile` renders the full app-icon tile; `glyph` renders the bare bird in currentColor. */
  variant?: 'tile' | 'glyph';
}

/** Product name shown across the desktop UI. Kept distinct from the official Antigravity runtime. */
export const APP_NAME = 'Tern';

const GLYPH_D =
  'M32,15.23C32.77,16.95 33.55,19.1 33.98,21.51C36.73,20.48 39.74,19.27 42.75,19.36C46.62,19.53 50.49,22.11 53.93,26.41C48.77,24.95 43.18,24.78 38.45,26.32C36.82,26.84 35.78,27.7 35.27,28.9L33.63,36.3L39.31,48.77L32,41.46L24.69,48.77L30.37,36.3L28.73,28.9C28.22,27.7 27.18,26.84 25.55,26.32C20.82,24.78 15.23,24.95 10.07,26.41C13.51,22.11 17.38,19.53 21.25,19.36C24.26,19.27 27.27,20.48 30.02,21.51C30.45,19.1 31.23,16.95 32,15.23Z';

/**
 * Tern brand mark: a gull-wing tern with a forked tail on an ink tile.
 * Intentionally monochrome-plus-cyan so it can never be mistaken for the
 * official multi-colour Antigravity arch.
 */
export const BrandMark = memo(function BrandMark({
  size = 18,
  className = '',
  variant = 'tile',
}: BrandMarkProps) {
  const uid = useId().replace(/:/g, '');
  const bgId = `tern-bg-${uid}`;
  const glyphId = `tern-glyph-${uid}`;

  if (variant === 'glyph') {
    return (
      <svg width={size} height={size} viewBox="0 0 64 64" aria-hidden="true" className={className}>
        <path d={GLYPH_D} fill="currentColor" transform="translate(32 32) scale(1.16) translate(-32 -32)" />
      </svg>
    );
  }

  return (
    <svg width={size} height={size} viewBox="0 0 64 64" fill="none" aria-hidden="true" className={className}>
      <defs>
        <linearGradient id={bgId} x1="0" y1="0" x2="0" y2="64" gradientUnits="userSpaceOnUse">
          <stop offset="0" stopColor="#26262E" />
          <stop offset="1" stopColor="#0A0A0E" />
        </linearGradient>
        <linearGradient id={glyphId} x1="0" y1="16" x2="0" y2="54" gradientUnits="userSpaceOnUse">
          <stop offset="0" stopColor="#FFFFFF" />
          <stop offset="1" stopColor="#A5F3FC" />
        </linearGradient>
      </defs>
      <rect x="2.5" y="2.5" width="59" height="59" rx="14" fill={`url(#${bgId})`} />
      <path d={GLYPH_D} fill={`url(#${glyphId})`} />
    </svg>
  );
});
