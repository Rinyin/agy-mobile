import type { ClipboardAttachment } from '../types/models';

const IMAGE_EXT_TO_MIME: Record<string, string> = {
  png: 'image/png',
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  webp: 'image/webp',
  gif: 'image/gif',
  bmp: 'image/bmp',
  svg: 'image/svg+xml',
  avif: 'image/avif',
};

const MIME_TO_EXT: Record<string, string> = {
  'image/png': 'png',
  'image/jpeg': 'jpg',
  'image/jpg': 'jpg',
  'image/webp': 'webp',
  'image/gif': 'gif',
  'image/bmp': 'bmp',
  'image/svg+xml': 'svg',
  'image/avif': 'avif',
};

const GENERIC_PASTED_IMAGE_NAMES = new Set([
  '',
  'image',
  'image.png',
  'image.jpg',
  'image.jpeg',
  'image.webp',
  'image.gif',
  'image.bmp',
  'blob',
  'blob.png',
  'clipboard',
  'clipboard.png',
  'pasted-image',
  'pasted-image.png',
  'screenshot',
  'screenshot.png',
]);

export function inferImageMimeFromName(filename: string): string {
  const clean = (filename || '').trim().toLowerCase();
  const dot = clean.lastIndexOf('.');
  if (dot < 0 || dot === clean.length - 1) return '';
  const ext = clean.slice(dot + 1);
  return IMAGE_EXT_TO_MIME[ext] ?? '';
}

export function isImageFile(file: Pick<File, 'name' | 'type'>): boolean {
  if (file.type && file.type.toLowerCase().startsWith('image/')) {
    return true;
  }
  return Boolean(inferImageMimeFromName(file.name));
}

export function formatPastedImageFilename(
  mimeType = 'image/png',
  now: Date = new Date(),
  index = 0
): string {
  const pad2 = (n: number) => String(n).padStart(2, '0');
  const stamp =
    `${now.getFullYear()}${pad2(now.getMonth() + 1)}${pad2(now.getDate())}` +
    `-${pad2(now.getHours())}${pad2(now.getMinutes())}${pad2(now.getSeconds())}`;
  const ext = MIME_TO_EXT[mimeType.toLowerCase()] ?? 'png';
  const suffix = index > 0 ? `-${index + 1}` : '';
  return `pasted-image-${stamp}${suffix}.${ext}`;
}

export function isGenericPastedImageName(name: string): boolean {
  return GENERIC_PASTED_IMAGE_NAMES.has((name || '').trim().toLowerCase());
}

/**
 * Ensures unnamed or generic browser clipboard images (e.g. `image.png`, `blob`, `""`)
 * receive a clean timestamped filename (`pasted-image-YYYYMMDD-HHmmss.png`) and accurate MIME type.
 */
export function normalizePastedFile(file: File, now: Date = new Date(), index = 0): File {
  const inferredMime = inferImageMimeFromName(file.name);
  const rawType = (file.type || '').trim();
  const isGenericName = isGenericPastedImageName(file.name);
  const resolvedMime =
    rawType || inferredMime || (isGenericName ? 'image/png' : 'application/octet-stream');

  if (resolvedMime.toLowerCase().startsWith('image/') && isGenericName) {
    const nextName = formatPastedImageFilename(resolvedMime, now, index);
    return new File([file], nextName, {
      type: resolvedMime,
      lastModified: file.lastModified || now.getTime(),
    });
  }

  if (!rawType && resolvedMime !== 'application/octet-stream') {
    return new File([file], file.name || formatPastedImageFilename(resolvedMime, now, index), {
      type: resolvedMime,
      lastModified: file.lastModified || now.getTime(),
    });
  }

  return file;
}

function fileSignature(f: File): string {
  return `${f.name}|${f.size}|${f.type}|${f.lastModified}`;
}

/**
 * Extracts and deduplicates image/file entries from a browser `ClipboardEvent.clipboardData`.
 * Also reports whether non-empty plain text is present so callers NEVER block normal text paste.
 */
export function extractClipboardFiles(
  clipboardData: DataTransfer | null | undefined,
  now: Date = new Date()
): { files: File[]; hasPlainText: boolean } {
  if (!clipboardData) {
    return { files: [], hasPlainText: false };
  }

  let plainText = '';
  try {
    plainText = clipboardData.getData('text/plain') || '';
  } catch {
    plainText = '';
  }
  const hasPlainText = plainText.length > 0;

  const rawFiles: File[] = [];
  const itemSigCounts = new Map<string, number>();

  const items = Array.from(clipboardData.items ?? []);
  for (const item of items) {
    const isFileOrImage =
      item.kind === 'file' || (typeof item.type === 'string' && item.type.toLowerCase().startsWith('image/'));
    if (!isFileOrImage) continue;
    const f = item.getAsFile();
    if (!f) continue;
    rawFiles.push(f);
    const sig = fileSignature(f);
    itemSigCounts.set(sig, (itemSigCounts.get(sig) ?? 0) + 1);
  }

  const remainingFromItems = new Map(itemSigCounts);
  const directFiles = Array.from(clipboardData.files ?? []);
  for (const f of directFiles) {
    const sig = fileSignature(f);
    const count = remainingFromItems.get(sig) ?? 0;
    if (count > 0) {
      remainingFromItems.set(sig, count - 1);
      continue;
    }
    rawFiles.push(f);
  }

  const normalized = rawFiles.map((f, idx) => normalizePastedFile(f, now, idx));
  return { files: normalized, hasPlainText };
}

/**
 * Converts a native Tauri `ClipboardAttachment` payload into a browser `File`
 * ready for `stageFiles()`.
 */
export function clipboardAttachmentToFile(
  att: ClipboardAttachment,
  now: Date = new Date(),
  index = 0
): File {
  const cleanB64 = (att.base64_data || '').replace(/^data:[^;]+;base64,/, '').trim();
  const binary = atob(cleanB64);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) {
    bytes[i] = binary.charCodeAt(i);
  }

  const mimeType =
    (att.mime_type || '').trim() ||
    inferImageMimeFromName(att.file_name || '') ||
    'image/png';
  const rawName = (att.file_name || '').trim();
  const fileName =
    rawName && !isGenericPastedImageName(rawName)
      ? rawName
      : formatPastedImageFilename(mimeType, now, index);

  return new File([bytes], fileName, {
    type: mimeType,
    lastModified: now.getTime(),
  });
}
