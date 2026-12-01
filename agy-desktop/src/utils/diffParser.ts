import type { DiffHunk, DiffLine, GitDiffFile } from '../types/models';

const HUNK_HEADER_RE = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@(.*)$/;

/**
 * Unified Diff parser producing file-grouped hunks with old/new line numbers
 * (parity with agy-mobile UnifiedDiffParser).
 */
export function parseUnifiedDiff(unifiedDiff: string): GitDiffFile[] {
  if (!unifiedDiff || !unifiedDiff.trim()) return [];
  const rawLines = unifiedDiff.replace(/\r\n/g, '\n').split('\n');
  const files: GitDiffFile[] = [];

  let currentOldPath: string | null = null;
  let currentNewPath: string | null = null;
  let currentStatus = 'M';
  let currentHunks: DiffHunk[] = [];
  let currentPatchLines: string[] = [];
  let currentHunkHeader: string | null = null;
  let currentHunkLines: DiffLine[] = [];
  let oldLine = 0;
  let newLine = 0;
  let additions = 0;
  let deletions = 0;

  const flushHunk = () => {
    if (!currentHunkHeader) return;
    currentHunks.push({ header: currentHunkHeader, lines: currentHunkLines });
    currentHunkHeader = null;
    currentHunkLines = [];
  };

  const flushFile = () => {
    flushHunk();
    const resolvedPath =
      (currentNewPath && currentNewPath !== '/dev/null' ? currentNewPath : null) ??
      (currentOldPath && currentOldPath !== '/dev/null' ? currentOldPath : null);
    if (!resolvedPath) return;

    files.push({
      path: resolvedPath,
      oldPath:
        currentOldPath && currentOldPath !== '/dev/null' && currentOldPath !== resolvedPath
          ? currentOldPath
          : null,
      status: currentStatus,
      additions,
      deletions,
      hunks: currentHunks,
      rawPatch: currentPatchLines.join('\n'),
    });

    currentOldPath = null;
    currentNewPath = null;
    currentStatus = 'M';
    currentHunks = [];
    currentPatchLines = [];
    additions = 0;
    deletions = 0;
  };

  for (const line of rawLines) {
    if (line.startsWith('diff --git ')) {
      flushFile();
      const parts = line.slice('diff --git '.length).split(' ');
      if (parts.length >= 2) {
        currentOldPath = parts[0].replace(/^a\//, '');
        currentNewPath = parts[1].replace(/^b\//, '');
      }
      currentPatchLines.push(line);
    } else if (line.startsWith('new file mode')) {
      currentStatus = 'A';
      currentPatchLines.push(line);
    } else if (line.startsWith('deleted file mode')) {
      currentStatus = 'D';
      currentPatchLines.push(line);
    } else if (line.startsWith('rename from ')) {
      currentStatus = 'R';
      currentOldPath = line.slice('rename from '.length).trim();
      currentPatchLines.push(line);
    } else if (line.startsWith('rename to ')) {
      currentStatus = 'R';
      currentNewPath = line.slice('rename to '.length).trim();
      currentPatchLines.push(line);
    } else if (line.startsWith('--- ')) {
      const p = line.slice(4).trim().replace(/^a\//, '');
      if (!currentOldPath) currentOldPath = p;
      if (p === '/dev/null') currentStatus = 'A';
      currentPatchLines.push(line);
    } else if (line.startsWith('+++ ')) {
      const p = line.slice(4).trim().replace(/^b\//, '');
      if (p === '/dev/null') {
        currentStatus = 'D';
      } else {
        currentNewPath = p;
      }
      currentPatchLines.push(line);
    } else if (line.startsWith('@@ ')) {
      flushHunk();
      currentHunkHeader = line;
      currentPatchLines.push(line);
      const match = HUNK_HEADER_RE.exec(line);
      if (match) {
        oldLine = Number.parseInt(match[1], 10) || 1;
        newLine = Number.parseInt(match[2], 10) || 1;
      }
      currentHunkLines.push({
        type: 'header',
        oldLineNumber: null,
        newLineNumber: null,
        content: line,
      });
    } else if (currentHunkHeader !== null) {
      currentPatchLines.push(line);
      if (line.startsWith('+')) {
        additions += 1;
        currentHunkLines.push({
          type: 'add',
          oldLineNumber: null,
          newLineNumber: newLine++,
          content: line.slice(1),
        });
      } else if (line.startsWith('-')) {
        deletions += 1;
        currentHunkLines.push({
          type: 'delete',
          oldLineNumber: oldLine++,
          newLineNumber: null,
          content: line.slice(1),
        });
      } else if (line.startsWith('\\ No newline')) {
        currentHunkLines.push({
          type: 'header',
          oldLineNumber: null,
          newLineNumber: null,
          content: line,
        });
      } else {
        const text = line.startsWith(' ') ? line.slice(1) : line;
        currentHunkLines.push({
          type: 'context',
          oldLineNumber: oldLine++,
          newLineNumber: newLine++,
          content: text,
        });
      }
    } else if (currentNewPath || currentOldPath) {
      currentPatchLines.push(line);
    }
  }

  flushFile();
  return files;
}

export interface SplitDiffRow {
  left: DiffLine | null;
  right: DiffLine | null;
  isHeader?: boolean;
  headerText?: string;
}

/**
 * Converts a parsed DiffHunk into side-by-side paired rows for Split Diff mode.
 */
export function buildSplitDiffRows(hunk: DiffHunk): SplitDiffRow[] {
  const rows: SplitDiffRow[] = [];
  const delBuf: DiffLine[] = [];
  const addBuf: DiffLine[] = [];

  const flushBuffers = () => {
    const maxLen = Math.max(delBuf.length, addBuf.length);
    for (let i = 0; i < maxLen; i++) {
      rows.push({
        left: delBuf[i] ?? null,
        right: addBuf[i] ?? null,
      });
    }
    delBuf.length = 0;
    addBuf.length = 0;
  };

  for (const line of hunk.lines) {
    if (line.type === 'header') {
      flushBuffers();
      rows.push({ left: null, right: null, isHeader: true, headerText: line.content });
    } else if (line.type === 'delete') {
      delBuf.push(line);
    } else if (line.type === 'add') {
      addBuf.push(line);
    } else {
      flushBuffers();
      rows.push({ left: line, right: line });
    }
  }
  flushBuffers();
  return rows;
}
