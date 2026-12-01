import { memo, useId } from 'react';

interface BrandMarkProps {
  size?: number;
  className?: string;
}

/**
 * Official Google Antigravity arch silhouette & 4-color soft radial mesh
 * strictly matching docs/ANTIGRAVITY_OFFICIAL_ICON.md (viewBox 0 0 180 180).
 */
export const BrandMark = memo(function BrandMark({ size = 18, className = '' }: BrandMarkProps) {
  const uid = useId().replace(/:/g, '');
  const clipId = `agy-clip-${uid}`;
  const gGreen = `agy-green-${uid}`;
  const gRed = `agy-red-${uid}`;
  const gYellow = `agy-yellow-${uid}`;
  const gBlue = `agy-blue-${uid}`;

  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 180 180"
      fill="none"
      aria-hidden="true"
      className={className}
    >
      <defs>
        <clipPath id={clipId}>
          <path d="M144.248 149.062C151.748 154.688 162.998 150.938 152.685 140.625C121.748 110.625 128.31 28.125 89.8727 28.125C51.4352 28.125 57.9977 110.625 27.0602 140.625C15.8102 151.875 27.9977 154.688 35.4977 149.062C64.5602 129.375 62.6852 94.6875 89.8727 94.6875C117.06 94.6875 115.185 129.375 144.248 149.062Z" />
        </clipPath>
        <radialGradient id={gGreen} cx="46" cy="76" r="56" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#00B95C" stopOpacity="0.95" />
          <stop offset="55%" stopColor="#00B95C" stopOpacity="0.55" />
          <stop offset="100%" stopColor="#00B95C" stopOpacity="0" />
        </radialGradient>
        <radialGradient id={gRed} cx="124" cy="54" r="56" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#FC413D" stopOpacity="0.95" />
          <stop offset="55%" stopColor="#FC413D" stopOpacity="0.6" />
          <stop offset="100%" stopColor="#FC413D" stopOpacity="0" />
        </radialGradient>
        <radialGradient id={gYellow} cx="74" cy="34" r="48" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#FBBC04" stopOpacity="1" />
          <stop offset="50%" stopColor="#FFE432" stopOpacity="0.72" />
          <stop offset="100%" stopColor="#FFE432" stopOpacity="0" />
        </radialGradient>
        <radialGradient id={gBlue} cx="90" cy="112" r="62" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#3186FF" stopOpacity="0.94" />
          <stop offset="55%" stopColor="#3186FF" stopOpacity="0.55" />
          <stop offset="100%" stopColor="#3186FF" stopOpacity="0" />
        </radialGradient>
      </defs>
      <g clipPath={`url(#${clipId})`}>
        <rect width="180" height="180" fill="#3186FF" />
        <rect width="180" height="180" fill={`url(#${gGreen})`} />
        <rect width="180" height="180" fill={`url(#${gRed})`} />
        <rect width="180" height="180" fill={`url(#${gYellow})`} />
        <rect width="180" height="180" fill={`url(#${gBlue})`} />
      </g>
    </svg>
  );
});
