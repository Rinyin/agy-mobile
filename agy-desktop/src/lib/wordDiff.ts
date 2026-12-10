import type { DiffHunk, DiffLine } from '../types/models';

export interface DiffSpan {
  text: string;
  changed: boolean;
}

export interface WordDiffResult {
  left: DiffSpan[];
  right: DiffSpan[];
  degraded: boolean;
}

export interface WordDiffOptions {
  /** Maximum tokens allowed per side before degrading to line-level highlight. */
  maxTokens?: number;
  /** Maximum characters allowed per line before degrading instantaneously. */
  maxChars?: number;
  /** Maximum DP table cell count (trimmed mid-slice m * n). */
  maxCells?: number;
  /** Maximum paired delete/add rows diffed inside a single contiguous hunk block. */
  maxPairedLines?: number;
}

export const DEFAULT_MAX_TOKENS = 200;
export const DEFAULT_MAX_CHARS = 400;
export const DEFAULT_MAX_CELLS = 40_000;
export const DEFAULT_MAX_PAIRED_LINES = 64;

const DIFF_TOKEN_RE = /[\p{L}\p{N}_]+|\s+|[^\p{L}\p{N}_\s]/gu;

/**
 * Splits a single diff line into identifiers/words, whitespace runs, and
 * individual punctuation symbols for crisp intra-line highlighting.
 */
export function tokenizeDiffLine(line: string): string[] {
  if (!line) return [];
  return line.match(DIFF_TOKEN_RE) ?? [line];
}

function pushSpan(spans: DiffSpan[], text: string, changed: boolean): void {
  if (!text) return;
  const last = spans[spans.length - 1];
  if (last && last.changed === changed) {
    last.text += text;
    return;
  }
  spans.push({ text, changed });
}

function degradeResult(oldLine: string, newLine: string): WordDiffResult {
  return {
    left: oldLine ? [{ text: oldLine, changed: false }] : [],
    right: newLine ? [{ text: newLine, changed: false }] : [],
    degraded: true,
  };
}

/**
 * Bounded token-level LCS diff between paired `-` and `+` lines.
 * When inputs exceed character, token, or DP-cell bounds (e.g. minified bundles),
 * it returns `degraded: true` with unemphasized full-line spans so callers keep
 * clean line-level diff backgrounds without stalling the renderer.
 */
export function computeWordDiff(
  oldLine: string,
  newLine: string,
  opts: WordDiffOptions = {}
): WordDiffResult {
  const maxTokens = opts.maxTokens ?? DEFAULT_MAX_TOKENS;
  const maxChars = opts.maxChars ?? DEFAULT_MAX_CHARS;
  const maxCells = opts.maxCells ?? DEFAULT_MAX_CELLS;

  if (oldLine === newLine) {
    const spans = oldLine ? [{ text: oldLine, changed: false }] : [];
    return { left: spans, right: spans.map((s) => ({ ...s })), degraded: false };
  }
  if (!oldLine) {
    return { left: [], right: [{ text: newLine, changed: true }], degraded: false };
  }
  if (!newLine) {
    return { left: [{ text: oldLine, changed: true }], right: [], degraded: false };
  }
  if (oldLine.length > maxChars || newLine.length > maxChars) {
    return degradeResult(oldLine, newLine);
  }

  const a = tokenizeDiffLine(oldLine);
  const b = tokenizeDiffLine(newLine);
  if (a.length > maxTokens || b.length > maxTokens) {
    return degradeResult(oldLine, newLine);
  }

  // Trim identical prefix and suffix tokens to minimize DP surface area.
  let start = 0;
  const minLen = Math.min(a.length, b.length);
  while (start < minLen && a[start] === b[start]) {
    start += 1;
  }

  let endA = a.length;
  let endB = b.length;
  while (endA > start && endB > start && a[endA - 1] === b[endB - 1]) {
    endA -= 1;
    endB -= 1;
  }

  const m = endA - start;
  const n = endB - start;
  const prefixText = start > 0 ? a.slice(0, start).join('') : '';
  const suffixText = endA < a.length ? a.slice(endA).join('') : '';

  if (m === 0 || n === 0) {
    const left: DiffSpan[] = [];
    const right: DiffSpan[] = [];
    pushSpan(left, prefixText, false);
    pushSpan(right, prefixText, false);
    if (m > 0) pushSpan(left, a.slice(start, endA).join(''), true);
    if (n > 0) pushSpan(right, b.slice(start, endB).join(''), true);
    pushSpan(left, suffixText, false);
    pushSpan(right, suffixText, false);
    return { left, right, degraded: false };
  }

  if (m * n > maxCells) {
    return degradeResult(oldLine, newLine);
  }

  const cols = n + 1;
  const dp = new Int32Array((m + 1) * cols);
  for (let i = m - 1; i >= 0; i -= 1) {
    const tokA = a[start + i];
    const row = i * cols;
    const nextRow = (i + 1) * cols;
    for (let j = n - 1; j >= 0; j -= 1) {
      if (tokA === b[start + j]) {
        dp[row + j] = dp[nextRow + j + 1] + 1;
      } else {
        const down = dp[nextRow + j];
        const rightCell = dp[row + j + 1];
        dp[row + j] = down >= rightCell ? down : rightCell;
      }
    }
  }

  const left: DiffSpan[] = [];
  const right: DiffSpan[] = [];
  pushSpan(left, prefixText, false);
  pushSpan(right, prefixText, false);

  let i = 0;
  let j = 0;
  while (i < m && j < n) {
    const tokA = a[start + i];
    const tokB = b[start + j];
    if (tokA === tokB) {
      pushSpan(left, tokA, false);
      pushSpan(right, tokB, false);
      i += 1;
      j += 1;
    } else if (dp[(i + 1) * cols + j] >= dp[i * cols + j + 1]) {
      pushSpan(left, tokA, true);
      i += 1;
    } else {
      pushSpan(right, tokB, true);
      j += 1;
    }
  }
  while (i < m) {
    pushSpan(left, a[start + i], true);
    i += 1;
  }
  while (j < n) {
    pushSpan(right, b[start + j], true);
    j += 1;
  }

  pushSpan(left, suffixText, false);
  pushSpan(right, suffixText, false);
  return { left, right, degraded: false };
}

/**
 * Pairs contiguous delete/add runs inside a hunk (`delBuf[i]` <-> `addBuf[i]`,
 * aligned with `buildSplitDiffRows`) and returns non-degraded inline spans keyed
 * by `DiffLine` object identity.
 */
export function computeHunkWordDiffs(
  hunk: DiffHunk,
  opts: WordDiffOptions = {}
): Map<DiffLine, DiffSpan[]> {
  const maxPairedLines = opts.maxPairedLines ?? DEFAULT_MAX_PAIRED_LINES;
  const result = new Map<DiffLine, DiffSpan[]>();
  const delBuf: DiffLine[] = [];
  const addBuf: DiffLine[] = [];

  const flush = () => {
    const pairs = Math.min(delBuf.length, addBuf.length);
    if (pairs > 0 && pairs <= maxPairedLines) {
      for (let i = 0; i < pairs; i += 1) {
        const leftLine = delBuf[i];
        const rightLine = addBuf[i];
        const diff = computeWordDiff(leftLine.content, rightLine.content, opts);
        if (!diff.degraded) {
          result.set(leftLine, diff.left);
          result.set(rightLine, diff.right);
        }
      }
    }
    delBuf.length = 0;
    addBuf.length = 0;
  };

  for (const line of hunk.lines) {
    if (line.type === 'delete') {
      if (addBuf.length > 0) flush();
      delBuf.push(line);
    } else if (line.type === 'add') {
      addBuf.push(line);
    } else {
      flush();
    }
  }
  flush();
  return result;
}
