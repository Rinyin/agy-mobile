import { describe, expect, it } from 'vitest';
import {
  clipboardAttachmentToFile,
  extractClipboardFiles,
  formatPastedImageFilename,
  inferImageMimeFromName,
  isImageFile,
  normalizePastedFile,
} from './clipboardPaste';

describe('Clipboard Paste Utilities', () => {
  const fixedNow = new Date(2026, 11, 1, 17, 5, 9); // 2026-12-01 17:05:09 local

  it('infers image MIME from extension and detects image files even when file.type is empty', () => {
    expect(inferImageMimeFromName('screen.PNG')).toBe('image/png');
    expect(inferImageMimeFromName('photo.jpeg')).toBe('image/jpeg');
    expect(inferImageMimeFromName('clip.webp')).toBe('image/webp');
    expect(inferImageMimeFromName('readme.md')).toBe('');

    expect(isImageFile({ name: 'shot.png', type: '' })).toBe(true);
    expect(isImageFile({ name: 'blob', type: 'image/png' })).toBe(true);
    expect(isImageFile({ name: 'notes.txt', type: 'text/plain' })).toBe(false);
  });

  it('normalizes unnamed and generic clipboard images to clean timestamped filenames', () => {
    const generic = new File([new Uint8Array([1, 2, 3])], 'image.png', { type: 'image/png' });
    const normalized = normalizePastedFile(generic, fixedNow, 0);
    expect(normalized.name).toBe('pasted-image-20261201-170509.png');
    expect(normalized.type).toBe('image/png');

    const unnamed = new File([new Uint8Array([4, 5])], '', { type: 'image/webp' });
    const normalizedUnnamed = normalizePastedFile(unnamed, fixedNow, 1);
    expect(normalizedUnnamed.name).toBe('pasted-image-20261201-170509-2.webp');
    expect(normalizedUnnamed.type).toBe('image/webp');

    // Meaningful user filenames are preserved cleanly
    const named = new File([new Uint8Array([6, 7])], 'architecture-diagram.png', { type: '' });
    const normalizedNamed = normalizePastedFile(named, fixedNow, 0);
    expect(normalizedNamed.name).toBe('architecture-diagram.png');
    expect(normalizedNamed.type).toBe('image/png');

    expect(formatPastedImageFilename('image/jpeg', fixedNow, 0)).toBe(
      'pasted-image-20261201-170509.jpg'
    );
  });

  it('extracts and deduplicates clipboardData.items and clipboardData.files without blocking plain text', () => {
    const imgFile = new File([new Uint8Array([10, 20, 30])], 'image.png', {
      type: 'image/png',
      lastModified: 1700000000000,
    });
    const extraFile = new File([new Uint8Array([99])], 'diagram.jpg', {
      type: 'image/jpeg',
      lastModified: 1700000000001,
    });

    const mockClipboard = {
      getData: () => '',
      items: [
        { kind: 'file', type: 'image/png', getAsFile: () => imgFile },
      ],
      files: [imgFile, extraFile],
    } as unknown as DataTransfer;

    const res = extractClipboardFiles(mockClipboard, fixedNow);
    expect(res.hasPlainText).toBe(false);
    expect(res.files).toHaveLength(2);
    expect(res.files[0].name).toBe('pasted-image-20261201-170509.png');
    expect(res.files[1].name).toBe('diagram.jpg');

    // Plain text paste reports hasPlainText=true and empty files
    const textClipboard = {
      getData: (t: string) => (t === 'text/plain' ? 'Hello Antigravity' : ''),
      items: [{ kind: 'string', type: 'text/plain', getAsFile: () => null }],
      files: [],
    } as unknown as DataTransfer;

    const textRes = extractClipboardFiles(textClipboard, fixedNow);
    expect(textRes.hasPlainText).toBe(true);
    expect(textRes.files).toHaveLength(0);
  });

  it('converts native Tauri ClipboardAttachment base64 payload into a valid File', () => {
    // 4 raw bytes: 0x89, 0x50, 0x4E, 0x47 -> iVBORw== (base64 for "\x89PNG")
    const b64 = btoa('\x89PNG');
    const file = clipboardAttachmentToFile(
      {
        file_name: 'pasted-image-20261201-170509.png',
        mime_type: 'image/png',
        base64_data: b64,
        file_path: null,
      },
      fixedNow
    );
    expect(file.name).toBe('pasted-image-20261201-170509.png');
    expect(file.type).toBe('image/png');
    expect(file.size).toBe(4);
  });
});
