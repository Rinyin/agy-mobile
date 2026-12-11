import { useEffect, useRef, useState, type WheelEvent } from 'react';
import { Download, FileText, X, ZoomIn, ZoomOut } from 'lucide-react';
import { isImeComposing } from '../../lib/ime';
import { useFocusTrap } from '../../lib/useFocusTrap';
import { useAppStore } from '../../state/useAppStore';
import { formatBytes } from '../../utils/format';

export function AttachmentPreviewModal() {
  const preview = useAppStore((s) => s.previewAttachment);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);
  const [scale, setScale] = useState(1);
  const dialogRef = useRef<HTMLDivElement>(null);

  useFocusTrap(dialogRef, Boolean(preview));

  useEffect(() => {
    setScale(1);
  }, [preview?.url, preview?.filename]);

  useEffect(() => {
    if (!preview) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (isImeComposing(e)) return;
      if (e.key === 'Escape') {
        e.preventDefault();
        e.stopPropagation();
        setPreviewAttachment(null);
      } else if (e.key === '+' || e.key === '=') {
        setScale((s) => Math.min(4, Math.round((s + 0.5) * 100) / 100));
      } else if (e.key === '-') {
        setScale((s) => Math.max(1, Math.round((s - 0.5) * 100) / 100));
      } else if (e.key === '0') {
        setScale(1);
      }
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, [preview, setPreviewAttachment]);

  if (!preview) return null;

  const isImage = preview.mimeType.startsWith('image/') && Boolean(preview.url);
  const close = () => setPreviewAttachment(null);

  const handleDownload = () => {
    if (!preview.url) return;
    const a = document.createElement('a');
    a.href = preview.url;
    a.download = preview.filename || 'attachment';
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);
  };

  const handleWheel = (e: WheelEvent<HTMLDivElement>) => {
    if (!isImage) return;
    const delta = e.deltaY < 0 ? 0.25 : -0.25;
    setScale((s) => Math.min(4, Math.max(1, Math.round((s + delta) * 100) / 100)));
  };

  if (isImage) {
    const isZoomed = scale > 1.05;
    return (
      <div
        ref={dialogRef}
        tabIndex={-1}
        role="dialog"
        aria-modal="true"
        aria-label={preview.filename || '图片预览'}
        data-testid="image-lightbox"
        onClick={close}
        onWheel={handleWheel}
        className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 backdrop-blur-md select-none focus:outline-none"
      >
        {/* Floating translucent glass action controls */}
        <div
          className="fixed top-5 right-5 z-10 flex items-center gap-2"
          onClick={(e) => e.stopPropagation()}
        >
          <button
            type="button"
            aria-label="缩小"
            title="缩小 (-)"
            disabled={scale <= 1}
            onClick={() => setScale((s) => Math.max(1, Math.round((s - 0.5) * 100) / 100))}
            className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/45 text-white/90 backdrop-blur-md transition hover:bg-black/65 disabled:opacity-35"
          >
            <ZoomOut className="h-4 w-4" />
          </button>
          <button
            type="button"
            aria-label="放大"
            title="放大 (+)"
            disabled={scale >= 4}
            onClick={() => setScale((s) => Math.min(4, Math.round((s + 0.5) * 100) / 100))}
            className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/45 text-white/90 backdrop-blur-md transition hover:bg-black/65 disabled:opacity-35"
          >
            <ZoomIn className="h-4 w-4" />
          </button>
          <button
            type="button"
            aria-label="下载图片"
            title="下载图片"
            onClick={handleDownload}
            className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/45 text-white/90 backdrop-blur-md transition hover:bg-black/65"
          >
            <Download className="h-4 w-4" />
          </button>
          <button
            type="button"
            aria-label="关闭预览"
            title="关闭预览 (Esc)"
            onClick={close}
            className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/45 text-white/90 backdrop-blur-md transition hover:bg-black/65"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* Center image stage */}
        <div
          className="flex max-h-[84vh] max-w-[90vw] overflow-auto p-4"
          onClick={(e) => e.stopPropagation()}
        >
          <img
            src={preview.url}
            alt={preview.filename}
            draggable={false}
            onDoubleClick={() => setScale((s) => (s > 1.05 ? 1 : 2.25))}
            style={{
              transform: `scale(${scale})`,
              transformOrigin: isZoomed ? 'top left' : 'center center',
            }}
            className={`m-auto max-h-[80vh] max-w-[86vw] rounded-2xl object-contain shadow-2xl transition-transform duration-200 ease-out ${
              isZoomed ? 'cursor-zoom-out' : 'cursor-zoom-in'
            }`}
          />
        </div>

        {/* Minimal bottom frosted caption pill */}
        <div
          onClick={(e) => e.stopPropagation()}
          className="fixed bottom-6 left-1/2 z-10 flex max-w-[80vw] -translate-x-1/2 items-center gap-2.5 rounded-full border border-white/15 bg-black/50 px-4 py-1.5 text-[12px] text-white/90 backdrop-blur-md"
        >
          <span className="min-w-0 max-w-[360px] truncate font-medium">{preview.filename}</span>
          {preview.size > 0 && (
            <>
              <span className="text-white/35">·</span>
              <span className="shrink-0 font-mono text-[11px] tabular-nums text-white/75">
                {formatBytes(preview.size)}
              </span>
            </>
          )}
          {isZoomed && (
            <button
              type="button"
              aria-label="重置缩放"
              title="重置缩放 (0)"
              onClick={() => setScale(1)}
              className="ml-0.5 shrink-0 rounded-full bg-white/15 px-2 py-0.5 font-mono text-[10.5px] font-medium tabular-nums text-white transition hover:bg-white/25"
            >
              {scale.toFixed(1)}×
            </button>
          )}
        </div>
      </div>
    );
  }

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label={preview.filename || '文件预览'}
      onClick={close}
      className="fixed inset-0 z-50 flex items-center justify-center bg-[var(--bg-overlay)] p-4 backdrop-blur-sm"
    >
      <div
        ref={dialogRef}
        tabIndex={-1}
        onClick={(e) => e.stopPropagation()}
        className="relative w-full max-w-md rounded-2xl border border-[var(--border-subtle)] bg-[var(--bg-surface)]/95 p-6 shadow-[var(--shadow-popover)] backdrop-blur-md focus:outline-none"
      >
        <button
          type="button"
          aria-label="关闭预览"
          title="关闭预览 (Esc)"
          onClick={close}
          className="absolute top-3.5 right-3.5 flex h-7 w-7 items-center justify-center rounded-lg text-[var(--ink-muted)] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
        >
          <X className="h-4 w-4" />
        </button>

        <div className="flex flex-col items-center justify-center gap-2.5 py-4 text-center">
          <div className="flex h-12 w-12 items-center justify-center rounded-2xl bg-[var(--bg-surface-subtle)] ring-1 ring-[var(--border-subtle)]">
            <FileText className="h-6 w-6 text-[var(--ink-muted)]" strokeWidth={1.6} />
          </div>
          <div className="w-full min-w-0 truncate text-[13.5px] font-semibold text-[var(--ink-primary)]">
            {preview.filename}
          </div>
          {preview.size > 0 && (
            <div className="font-mono text-[11.5px] tabular-nums text-[var(--ink-muted)]">
              {formatBytes(preview.size)}
            </div>
          )}
          {preview.url && (
            <button
              type="button"
              onClick={handleDownload}
              className="mt-2 inline-flex items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-surface-subtle)] px-3.5 py-1.5 text-[12px] font-medium text-[var(--ink-primary)] transition hover:bg-[var(--bg-surface-hover)]"
            >
              <Download className="h-3.5 w-3.5" />
              <span>下载</span>
            </button>
          )}
        </div>
      </div>
    </div>
  );
}
