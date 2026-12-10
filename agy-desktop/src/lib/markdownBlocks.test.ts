import { describe, expect, it } from 'vitest';
import { splitMarkdownBlocks } from './markdownBlocks';
import { MIN_EDGE_VISIBLE_PX, computeStickyClipMetrics } from './useStickyPromptClip';

describe('splitMarkdownBlocks', () => {
  it('marks earlier blocks finalized and only the active tail non-finalized while streaming', () => {
    const md = 'First paragraph.\n\nSecond paragraph.\n\nStreaming tail';
    const streaming = splitMarkdownBlocks(md, true);
    expect(streaming).toEqual([
      { key: 'b_0', content: 'First paragraph.', finalized: true },
      { key: 'b_1', content: 'Second paragraph.', finalized: true },
      { key: 'b_2', content: 'Streaming tail', finalized: false },
    ]);

    const settled = splitMarkdownBlocks(md, false);
    expect(settled.every((b) => b.finalized)).toBe(true);
  });

  it('keeps fenced code blocks (including blank lines, tildes, and unclosed tails) intact', () => {
    const md = [
      'Intro text',
      '',
      '```ts',
      'const a = 1;',
      '',
      'const b = 2;',
      '```',
      '',
      '~~~bash',
      'echo "open during stream"',
      '',
      'echo "still open"',
    ].join('\n');

    const blocks = splitMarkdownBlocks(md, true);
    expect(blocks).toHaveLength(3);
    expect(blocks[0]).toEqual({ key: 'b_0', content: 'Intro text', finalized: true });
    expect(blocks[1].content).toContain('const a = 1;\n\nconst b = 2;');
    expect(blocks[1].finalized).toBe(true);
    expect(blocks[2].content).toContain('echo "still open"');
    expect(blocks[2].finalized).toBe(false);
  });

  it('keeps reference-style Markdown documents unified so cross-block links resolve', () => {
    const md = 'See [docs][ref].\n\nMore prose.\n\n[ref]: https://example.com';
    const blocks = splitMarkdownBlocks(md, true);
    expect(blocks).toHaveLength(1);
    expect(blocks[0].finalized).toBe(false);
  });

  it('keeps multi-line HTML comments together across blank lines', () => {
    const md = '<!-- line 1\n\nline 2 -->\n\nVisible paragraph';
    const blocks = splitMarkdownBlocks(md, false);
    expect(blocks).toHaveLength(2);
    expect(blocks[0].content).toBe('<!-- line 1\n\nline 2 -->');
    expect(blocks[1].content).toBe('Visible paragraph');
  });
});

describe('computeStickyClipMetrics', () => {
  it('returns zero clip when prompt is unpinned and gates edge fade on MIN_EDGE_VISIBLE_PX', () => {
    expect(
      computeStickyClipMetrics(
        { top: 100, bottom: 600 },
        { top: 130, bottom: 180 },
        { top: 175, bottom: 500 }
      )
    ).toEqual({ clipPx: 0, showEdge: false });

    expect(
      computeStickyClipMetrics(
        { top: 100, bottom: 100 + 50 + MIN_EDGE_VISIBLE_PX },
        { top: 100, bottom: 150 },
        { top: 112, bottom: 500 }
      )
    ).toEqual({ clipPx: 38, showEdge: true });

    expect(
      computeStickyClipMetrics(
        { top: 100, bottom: 100 + 50 + MIN_EDGE_VISIBLE_PX - 1 },
        { top: 100, bottom: 150 },
        { top: 112, bottom: 500 }
      )
    ).toEqual({ clipPx: 38, showEdge: false });
  });
});
