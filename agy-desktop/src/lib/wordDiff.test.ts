import { describe, expect, it } from 'vitest';
import type { DiffHunk, DiffLine } from '../types/models';
import { computeHunkWordDiffs, computeWordDiff, tokenizeDiffLine } from './wordDiff';

function joinText(spans: { text: string }[]): string {
  return spans.map((s) => s.text).join('');
}

describe('wordDiff', () => {
  it('tokenizes identifiers, whitespace, punctuation, and unicode text cleanly', () => {
    expect(tokenizeDiffLine('const count = 42;')).toEqual([
      'const',
      ' ',
      'count',
      ' ',
      '=',
      ' ',
      '42',
      ';',
    ]);
    expect(tokenizeDiffLine('你好 world!')).toEqual(['你好', ' ', 'world', '!']);
    expect(tokenizeDiffLine('')).toEqual([]);
  });

  it('highlights only changed tokens between paired lines and coalesces spans', () => {
    const res = computeWordDiff(
      'const timeoutMs = 1500;',
      'const retryTimeoutMs = 3000;'
    );
    expect(res.degraded).toBe(false);
    expect(joinText(res.left)).toBe('const timeoutMs = 1500;');
    expect(joinText(res.right)).toBe('const retryTimeoutMs = 3000;');
    expect(res.left.filter((s) => s.changed).map((s) => s.text)).toEqual(['timeoutMs', '1500']);
    expect(res.right.filter((s) => s.changed).map((s) => s.text)).toEqual([
      'retryTimeoutMs',
      '3000',
    ]);
  });

  it('handles identical lines and pure insert/delete cases', () => {
    const same = computeWordDiff('return ok;', 'return ok;');
    expect(same.degraded).toBe(false);
    expect(same.left).toEqual([{ text: 'return ok;', changed: false }]);
    expect(same.right).toEqual([{ text: 'return ok;', changed: false }]);

    const ins = computeWordDiff('', 'added');
    expect(ins.degraded).toBe(false);
    expect(ins.left).toEqual([]);
    expect(ins.right).toEqual([{ text: 'added', changed: true }]);

    const del = computeWordDiff('removed', '');
    expect(del.degraded).toBe(false);
    expect(del.left).toEqual([{ text: 'removed', changed: true }]);
    expect(del.right).toEqual([]);

    const midInsert = computeWordDiff('fn(a, c)', 'fn(a, b, c)');
    expect(midInsert.degraded).toBe(false);
    expect(midInsert.left.every((s) => !s.changed)).toBe(true);
    expect(midInsert.right.filter((s) => s.changed).map((s) => s.text)).toEqual(['b, ']);
  });

  it('degrades instantaneously when char, token, or cell limits are exceeded', () => {
    const hugeA = 'a'.repeat(401);
    const hugeB = 'b'.repeat(401);
    const byChars = computeWordDiff(hugeA, hugeB);
    expect(byChars.degraded).toBe(true);
    expect(byChars.left).toEqual([{ text: hugeA, changed: false }]);
    expect(byChars.right).toEqual([{ text: hugeB, changed: false }]);

    const manyTokensA = Array.from({ length: 12 }, (_, i) => `a${i}`).join(' ');
    const manyTokensB = Array.from({ length: 12 }, (_, i) => `b${i}`).join(' ');
    const byTokens = computeWordDiff(manyTokensA, manyTokensB, { maxTokens: 10 });
    expect(byTokens.degraded).toBe(true);

    const byCells = computeWordDiff(manyTokensA, manyTokensB, { maxTokens: 100, maxCells: 25 });
    expect(byCells.degraded).toBe(true);
  });

  it('pairs contiguous delete/add lines inside a hunk and honors maxPairedLines guard', () => {
    const del1: DiffLine = { type: 'delete', oldLineNumber: 1, newLineNumber: null, content: 'let x = 1;' };
    const add1: DiffLine = { type: 'add', oldLineNumber: null, newLineNumber: 1, content: 'let x = 2;' };
    const addExtra: DiffLine = { type: 'add', oldLineNumber: null, newLineNumber: 2, content: 'let y = 3;' };
    const hunk: DiffHunk = {
      header: '@@ -1,1 +1,2 @@',
      lines: [
        { type: 'header', oldLineNumber: null, newLineNumber: null, content: '@@ -1,1 +1,2 @@' },
        del1,
        add1,
        addExtra,
      ],
    };

    const mapped = computeHunkWordDiffs(hunk);
    expect(mapped.get(del1)?.filter((s) => s.changed).map((s) => s.text)).toEqual(['1']);
    expect(mapped.get(add1)?.filter((s) => s.changed).map((s) => s.text)).toEqual(['2']);
    expect(mapped.has(addExtra)).toBe(false);

    // Block exceeding maxPairedLines degrades cleanly to empty map.
    const bigDel: DiffLine[] = Array.from({ length: 4 }, (_, i) => ({
      type: 'delete',
      oldLineNumber: i + 1,
      newLineNumber: null,
      content: `old_${i}`,
    }));
    const bigAdd: DiffLine[] = Array.from({ length: 4 }, (_, i) => ({
      type: 'add',
      oldLineNumber: null,
      newLineNumber: i + 1,
      content: `new_${i}`,
    }));
    const skipped = computeHunkWordDiffs(
      { header: '@@ -1,4 +1,4 @@', lines: [...bigDel, ...bigAdd] },
      { maxPairedLines: 3 }
    );
    expect(skipped.size).toBe(0);
  });
});
