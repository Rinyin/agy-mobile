import { memo, useEffect, useMemo, useRef, useState, type MouseEvent } from 'react';
import ReactMarkdown, { type Components } from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Check, Copy, Hash, WrapText } from 'lucide-react';
import { splitMarkdownBlocks } from '../lib/markdownBlocks';
import { useAppStore } from '../state/useAppStore';
import { classifyMarkdownHref, markdownUrlTransform } from '../utils/fileLinkResolver';
import { tokenizeCode, type SyntaxToken } from '../utils/syntax';

const REMARK_PLUGINS = [remarkGfm];

interface MarkdownBlockProps {
  text: string;
  isStreaming?: boolean;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
  className?: string;
}

const MemoMarkdownSegment = memo(function MemoMarkdownSegment({
  content,
  components,
}: {
  content: string;
  components: Components;
}) {
  return (
    <ReactMarkdown
      remarkPlugins={REMARK_PLUGINS}
      urlTransform={markdownUrlTransform}
      components={components}
    >
      {content}
    </ReactMarkdown>
  );
});

export const MarkdownBlock = memo(function MarkdownBlock({
  text,
  isStreaming = false,
  onOpenFileLink,
  className = '',
}: MarkdownBlockProps) {
  const storeOpenFileLink = useAppStore((s) => s.openFileLink);
  const handleOpenFileLink = onOpenFileLink ?? storeOpenFileLink;

  const segments = useMemo(() => splitMarkdownBlocks(text, isStreaming), [text, isStreaming]);

  const components = useMemo<Components>(
    () => ({
      pre({ children }) {
        return <>{children}</>;
      },
      img({ node: _node, src, alt, ...props }) {
        if (!src) {
          return null;
        }
        return <img {...props} src={src} alt={alt ?? ''} />;
      },
      a({ node: _node, href, children, title, ...props }) {
        const rawHref = typeof href === 'string' ? href : '';
        const classified = classifyMarkdownHref(rawHref);

        if (classified.kind === 'external') {
          return (
            <a
              {...props}
              href={classified.href}
              title={title || classified.href}
              target={classified.externalTargetBlank ? '_blank' : undefined}
              rel={classified.externalTargetBlank ? 'noopener noreferrer' : undefined}
            >
              {children}
            </a>
          );
        }

        if (classified.kind === 'anchor') {
          return (
            <a {...props} href={classified.href} title={title}>
              {children}
            </a>
          );
        }

        if (classified.kind === 'unsafe') {
          return (
            <span
              title={title || classified.reason}
              className="text-[var(--ink-muted)] underline decoration-dotted"
            >
              {children}
            </span>
          );
        }

        const handleActivate = (e: MouseEvent<HTMLAnchorElement>) => {
          e.preventDefault();
          e.stopPropagation();
          void handleOpenFileLink(classified.href);
        };

        return (
          <a
            {...props}
            href="#file-preview"
            data-file-href={classified.href}
            title={title || `Open in Files Inspector: ${classified.href}`}
            onClick={handleActivate}
            onAuxClick={(e) => {
              e.preventDefault();
              e.stopPropagation();
            }}
            className="cursor-pointer"
          >
            {children}
          </a>
        );
      },
      code({ className: codeClassName, children, ...props }) {
        const match = /language-([\w+-]+)/.exec(codeClassName || '');
        const rawText = String(children ?? '').replace(/\n$/, '');
        const isBlock = Boolean(match) || rawText.includes('\n');
        if (!isBlock) {
          return (
            <code className={codeClassName} {...props}>
              {children}
            </code>
          );
        }
        return <CodeBlock code={rawText} language={match?.[1] || 'text'} />;
      },
    }),
    [handleOpenFileLink]
  );

  return (
    <div className={className ? `agy-prose ${className}` : 'agy-prose'}>
      {segments.map((seg) => (
        <MemoMarkdownSegment key={seg.key} content={seg.content} components={components} />
      ))}
    </div>
  );
});

function splitTokensByLine(tokens: readonly SyntaxToken[]): SyntaxToken[][] {
  const lines: SyntaxToken[][] = [[]];
  for (const tok of tokens) {
    const parts = tok.text.split('\n');
    for (let i = 0; i < parts.length; i += 1) {
      if (i > 0) lines.push([]);
      if (parts[i].length > 0) {
        lines[lines.length - 1].push({ text: parts[i], className: tok.className });
      }
    }
  }
  return lines;
}

export const CodeBlock = memo(function CodeBlock({
  code,
  language = 'text',
}: {
  code: string;
  language?: string;
}) {
  const [copied, setCopied] = useState(false);
  const [wrapLines, setWrapLines] = useState(false);
  const [showLineNumbers, setShowLineNumbers] = useState(false);
  const copyTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(
    () => () => {
      if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current);
    },
    []
  );

  const tokens = useMemo(() => tokenizeCode(code, language), [code, language]);
  const isMultiLine = code.includes('\n');
  const tokenLines = useMemo(
    () => (showLineNumbers && isMultiLine ? splitTokensByLine(tokens) : null),
    [showLineNumbers, isMultiLine, tokens]
  );

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(code);
      setCopied(true);
      if (copyTimerRef.current !== null) clearTimeout(copyTimerRef.current);
      copyTimerRef.current = setTimeout(() => {
        copyTimerRef.current = null;
        setCopied(false);
      }, 1600);
    } catch {
      // clipboard blocked in headless
    }
  };

  return (
    <div className="my-2.5 overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-code)]">
      <div className="flex items-center justify-between gap-2 border-b border-[var(--border-subtle)] px-3 py-1.5 text-[11px] text-[var(--ink-muted)]">
        <span className="font-mono uppercase tracking-wider">{language}</span>
        <div className="flex items-center gap-1">
          {isMultiLine && (
            <button
              type="button"
              aria-pressed={showLineNumbers}
              aria-label="Toggle line numbers"
              title="切换行号"
              onClick={() => setShowLineNumbers((v) => !v)}
              className={`flex items-center rounded px-1.5 py-0.5 text-[11px] transition ${
                showLineNumbers
                  ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                  : 'hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
              }`}
            >
              <Hash className="h-3 w-3" />
            </button>
          )}
          <button
            type="button"
            aria-pressed={wrapLines}
            aria-label="Toggle line wrap"
            title="切换自动换行"
            onClick={() => setWrapLines((v) => !v)}
            className={`flex items-center rounded px-1.5 py-0.5 text-[11px] transition ${
              wrapLines
                ? 'bg-[var(--bg-surface-active)] text-[var(--ink-primary)]'
                : 'hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]'
            }`}
          >
            <WrapText className="h-3 w-3" />
          </button>
          <button
            type="button"
            onClick={() => void handleCopy()}
            className="flex items-center gap-1 rounded px-1.5 py-0.5 text-[11px] transition hover:bg-[var(--bg-surface-hover)] hover:text-[var(--ink-primary)]"
          >
            {copied ? (
              <>
                <Check className="h-3 w-3 text-[var(--ok)]" />
                <span>Copied</span>
              </>
            ) : (
              <>
                <Copy className="h-3 w-3" />
                <span>Copy</span>
              </>
            )}
          </button>
        </div>
      </div>
      <pre
        className={`m-0 p-3 font-mono text-[12.5px] leading-[1.55] text-[var(--ink-primary)] ${
          wrapLines ? 'whitespace-pre-wrap break-words' : 'overflow-x-auto'
        }`}
      >
        <code>
          {tokenLines
            ? tokenLines.map((lineTokens, lineIdx) => (
                <div key={lineIdx} className="flex">
                  <span
                    aria-hidden="true"
                    className="mr-3 inline-block w-7 shrink-0 select-none text-right text-[11px] tabular-nums text-[var(--ink-faint)]"
                  >
                    {lineIdx + 1}
                  </span>
                  <span className="min-w-0 flex-1">
                    {lineTokens.length > 0
                      ? lineTokens.map((tok, idx) =>
                          tok.className ? (
                            <span key={idx} className={tok.className}>
                              {tok.text}
                            </span>
                          ) : (
                            tok.text
                          )
                        )
                      : ' '}
                  </span>
                </div>
              ))
            : tokens.map((tok, idx) =>
                tok.className ? (
                  <span key={idx} className={tok.className}>
                    {tok.text}
                  </span>
                ) : (
                  tok.text
                )
              )}
        </code>
      </pre>
    </div>
  );
});
