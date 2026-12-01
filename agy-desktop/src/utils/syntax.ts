export interface SyntaxToken {
  text: string;
  className?: string;
}

const KEYWORDS = new Set([
  'async',
  'await',
  'break',
  'case',
  'catch',
  'class',
  'const',
  'continue',
  'def',
  'default',
  'defer',
  'else',
  'enum',
  'export',
  'extends',
  'false',
  'finally',
  'fn',
  'for',
  'from',
  'func',
  'function',
  'go',
  'if',
  'impl',
  'import',
  'in',
  'interface',
  'let',
  'match',
  'mod',
  'mut',
  'new',
  'nil',
  'None',
  'null',
  'package',
  'private',
  'pub',
  'public',
  'range',
  'return',
  'select',
  'self',
  'static',
  'struct',
  'switch',
  'throw',
  'trait',
  'true',
  'True',
  'False',
  'try',
  'type',
  'typeof',
  'undefined',
  'use',
  'val',
  'var',
  'void',
  'where',
  'while',
  'yield',
]);

const TYPES = new Set([
  'any',
  'bool',
  'boolean',
  'byte',
  'error',
  'float64',
  'int',
  'int64',
  'number',
  'object',
  'Option',
  'Promise',
  'Record',
  'Result',
  'string',
  'String',
  'u32',
  'u64',
  'usize',
  'Vec',
]);

const TOKEN_RE =
  /(\/\/[^\n]*|#[^\n]*|\/\*[\s\S]*?\*\/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|`(?:\\.|[^`\\])*`|\b\d+(?:\.\d+)?\b|\b[A-Za-z_][A-Za-z0-9_]*\b)/g;

/**
 * Fast, zero-bloat single-line or multi-line syntax highlighter.
 * Designed for 60fps rendering inside code blocks, diffs, and the Files viewer.
 */
export function tokenizeCode(code: string, language = ''): SyntaxToken[] {
  if (!code) return [];
  const lang = language.toLowerCase();
  const isPlain = lang === 'text' || lang === 'plain' || lang === 'txt';
  if (isPlain) {
    return [{ text: code }];
  }

  const tokens: SyntaxToken[] = [];
  let lastIdx = 0;
  TOKEN_RE.lastIndex = 0;
  let match: RegExpExecArray | null;

  while ((match = TOKEN_RE.exec(code)) !== null) {
    if (match.index > lastIdx) {
      tokens.push({ text: code.slice(lastIdx, match.index) });
    }
    const raw = match[0];
    let cls: string | undefined;

    if (raw.startsWith('//') || raw.startsWith('/*') || (raw.startsWith('#') && isHashCommentLang(lang))) {
      cls = 'tok-cmt';
    } else if (raw.startsWith('"') || raw.startsWith("'") || raw.startsWith('`')) {
      cls = 'tok-str';
    } else if (/^\d/.test(raw)) {
      cls = 'tok-num';
    } else if (KEYWORDS.has(raw)) {
      cls = 'tok-kw';
    } else if (TYPES.has(raw) || /^[A-Z][A-Za-z0-9_]+$/.test(raw)) {
      cls = 'tok-type';
    } else {
      const nextChar = code[match.index + raw.length];
      if (nextChar === '(') {
        cls = 'tok-fn';
      }
    }

    tokens.push(cls ? { text: raw, className: cls } : { text: raw });
    lastIdx = match.index + raw.length;
  }

  if (lastIdx < code.length) {
    tokens.push({ text: code.slice(lastIdx) });
  }
  return tokens;
}

function isHashCommentLang(lang: string): boolean {
  return (
    lang === 'py' ||
    lang === 'python' ||
    lang === 'sh' ||
    lang === 'bash' ||
    lang === 'zsh' ||
    lang === 'powershell' ||
    lang === 'ps1' ||
    lang === 'yaml' ||
    lang === 'yml' ||
    lang === 'toml' ||
    lang === ''
  );
}

export function detectLanguageFromPath(filePath: string): string {
  const ext = filePath.split('.').pop()?.toLowerCase() ?? '';
  const map: Record<string, string> = {
    ts: 'typescript',
    tsx: 'tsx',
    js: 'javascript',
    jsx: 'jsx',
    go: 'go',
    rs: 'rust',
    py: 'python',
    kt: 'kotlin',
    java: 'java',
    json: 'json',
    yaml: 'yaml',
    yml: 'yaml',
    toml: 'toml',
    md: 'markdown',
    css: 'css',
    html: 'html',
    sh: 'bash',
    ps1: 'powershell',
    sql: 'sql',
  };
  return map[ext] ?? '';
}
