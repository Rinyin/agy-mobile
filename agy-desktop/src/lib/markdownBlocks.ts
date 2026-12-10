/**
 * Splits Markdown into top-level finalized blocks plus an active streaming tail block
 * so `React.memo` avoids re-parsing completed paragraphs and fenced code blocks per token.
 */

export interface MarkdownBlockSegment {
  key: string;
  content: string;
  finalized: boolean;
}

const FENCE_OPEN_RE = /^[ ]{0,3}(`{3,}|~{3,})/;
const REF_DEF_RE = /^[ ]{0,3}\[[^\]\r\n]+\]:[ \t]*\S/;

function isClosingFence(line: string, markerChar: string, markerLen: number): boolean {
  const trimmed = line.replace(/[ \t]+$/, '');
  const match = /^[ ]{0,3}(`{3,}|~{3,})$/.exec(trimmed);
  if (!match) return false;
  const fence = match[1];
  return fence[0] === markerChar && fence.length >= markerLen;
}

function hasReferenceLinkDefinitions(lines: readonly string[]): boolean {
  let fenceChar: string | null = null;
  let fenceLen = 0;
  for (const line of lines) {
    if (fenceChar) {
      if (isClosingFence(line, fenceChar, fenceLen)) {
        fenceChar = null;
        fenceLen = 0;
      }
      continue;
    }
    const open = FENCE_OPEN_RE.exec(line);
    if (open) {
      const marker = open[1];
      const rest = line.slice(open[0].length);
      if (marker[0] === '`' && rest.includes('`')) continue;
      fenceChar = marker[0];
      fenceLen = marker.length;
      continue;
    }
    if (REF_DEF_RE.test(line)) return true;
  }
  return false;
}

export function splitMarkdownBlocks(
  raw: string,
  isStreaming = false
): MarkdownBlockSegment[] {
  if (!raw) return [];
  const normalized = raw.replace(/\r\n/g, '\n');
  const lines = normalized.split('\n');

  // Preserve single document parsing when reference-style link definitions exist across blocks.
  if (hasReferenceLinkDefinitions(lines)) {
    return [{ key: 'b_0', content: normalized, finalized: !isStreaming }];
  }

  const blocks: string[] = [];
  let current: string[] = [];
  let fenceChar: string | null = null;
  let fenceLen = 0;
  let inHtmlComment = false;

  const flush = () => {
    if (current.length === 0) return;
    const joined = current.join('\n');
    if (joined.trim().length > 0) {
      blocks.push(joined);
    }
    current = [];
  };

  for (const line of lines) {
    if (fenceChar) {
      current.push(line);
      if (isClosingFence(line, fenceChar, fenceLen)) {
        fenceChar = null;
        fenceLen = 0;
      }
      continue;
    }

    if (inHtmlComment) {
      current.push(line);
      if (line.includes('-->')) {
        inHtmlComment = false;
      }
      continue;
    }

    const open = FENCE_OPEN_RE.exec(line);
    if (open) {
      const marker = open[1];
      const rest = line.slice(open[0].length);
      if (!(marker[0] === '`' && rest.includes('`'))) {
        fenceChar = marker[0];
        fenceLen = marker.length;
        current.push(line);
        continue;
      }
    }

    if (line.includes('<!--') && !line.includes('-->')) {
      inHtmlComment = true;
      current.push(line);
      continue;
    }

    if (/^[ \t]*$/.test(line)) {
      flush();
      continue;
    }

    current.push(line);
  }
  flush();

  if (blocks.length === 0) {
    return [];
  }

  return blocks.map((content, idx) => ({
    key: `b_${idx}`,
    content,
    finalized: !isStreaming || idx < blocks.length - 1,
  }));
}
