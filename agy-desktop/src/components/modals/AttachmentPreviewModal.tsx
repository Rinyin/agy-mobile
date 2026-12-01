import { FileText } from 'lucide-react';
import { useAppStore } from '../../state/useAppStore';
import { formatBytes } from '../../utils/format';
import { ModalShell } from './EcosystemModal';

export function AttachmentPreviewModal() {
  const preview = useAppStore((s) => s.previewAttachment);
  const setPreviewAttachment = useAppStore((s) => s.setPreviewAttachment);

  if (!preview) return null;
  const isImage = preview.mimeType.startsWith('image/') && Boolean(preview.url);

  return (
    <ModalShell
      title={preview.filename}
      subtitle={`${preview.mimeType || 'file'} · ${formatBytes(preview.size)}`}
      onClose={() => setPreviewAttachment(null)}
      maxWidth="max-w-2xl"
    >
      {isImage ? (
        <div className="flex justify-center">
          <img
            src={preview.url}
            alt={preview.filename}
            className="max-h-[65vh] rounded-xl border border-[var(--border-subtle)] object-contain"
          />
        </div>
      ) : (
        <div className="flex flex-col items-center justify-center gap-2 rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-surface-subtle)] py-10 text-[var(--ink-muted)]">
          <FileText className="h-9 w-9 text-[var(--ink-faint)]" strokeWidth={1.5} />
          <div className="text-[13px] font-medium text-[var(--ink-primary)]">{preview.filename}</div>
          <div className="text-[11.5px]">
            {preview.mimeType || 'application/octet-stream'} · {formatBytes(preview.size)}
          </div>
        </div>
      )}
    </ModalShell>
  );
}
