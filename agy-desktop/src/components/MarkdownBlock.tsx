import { memo, useMemo, useState, type MouseEvent } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Check, Copy } from 'lucide-react';
import { useAppStore } from '../state/useAppStore';
import { classifyMarkdownHref, markdownUrlTransform } from '../utils/fileLinkResolver';
import { tokenizeCode } from '../utils/syntax';

interface MarkdownBlockProps {
  text: string;
  onOpenFileLink?: (href: string) => void | Promise<unknown>;
}

export const MarkdownBlock = memo(function MarkdownBlock({
  text,
  onOpenFileLink,
}: MarkdownBlockProps) {
  const storeOpenFileLink = useAppStore((s) => s.openFileLink);
  const handleOpenFileLink = onOpenFileLink ?? storeOpenFileLink;

  return (
    <div className="agy-prose">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        urlTransform={markdownUrlTransform}
        components={{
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
          code({ className, children, ...props }) {
            const match = /language-([\w+-]+)/.exec(className || '');
            const rawText = String(children ?? '').replace(/\n$/, '');
            const isBlock = Boolean(match) || rawText.includes('\n');
            if (!isBlock) {
              return (
                <code className={className} {...props}>
                  {children}
                </code>
              );
            }
            return <CodeBlock code={rawText} language={match?.[1] || 'text'} />;
          },
        }}
      >
        {text}
      </ReactMarkdown>
    </div>
  );
});

export const CodeBlock = memo(function CodeBlock({
  code,
  language = 'text',
}: {
  code: string;
  language?: string;
}) {
  const [copied, setCopied] = useState(false);
  const tokens = useMemo(() => tokenizeCode(code, language), [code, language]);

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(code);
      setCopied(true);
      setTimeout(() => setCopied(false), 1600);
    } catch {
      // clipboard blocked in headless
    }
  };

  return (
    <div className="my-2.5 overflow-hidden rounded-xl border border-[var(--border-subtle)] bg-[var(--bg-code)]">
      <div className="flex items-center justify-between border-b border-[var(--border-subtle)] px-3 py-1.5 text-[11px] text-[var(--ink-muted)]">
        <span className="font-mono uppercase tracking-wider">{language}</span>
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
      <pre className="m-0 overflow-x-auto p-3 font-mono text-[12.5px] leading-[1.55] text-[var(--ink-primary)]">
        <code>
          {tokens.map((tok, idx) =>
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
