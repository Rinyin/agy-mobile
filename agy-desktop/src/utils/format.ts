import type { ChatItem, ContextUsage, SessionSummary } from '../types/models';
export {
  MAX_STREAM_CHUNK_GAP_MS,
  MIN_GENERATION_DURATION_MS,
  accumulateSessionMetrics,
  calculateCacheStats,
  calculateGeneratedTokens,
  calculateTps,
  computeTurnMetricsFromUsage,
  estimateStreamingTps,
  formatDurationMs,
  formatPercent1,
  formatTps,
  parseSessionMetrics,
  parseTurnMetrics,
} from './metrics';

export const EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS = 512 * 1024; // 524,288

export function normalizeContextUsage(usage: ContextUsage): ContextUsage {
  const rawWindow =
    usage.raw_context_window_size > 0
      ? usage.raw_context_window_size
      : usage.context_window_size > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
        ? usage.context_window_size
        : 0;
  const effectiveWindow =
    usage.context_window_size > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
      ? EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
      : usage.context_window_size;
  const used = usage.used_tokens > 0 ? usage.used_tokens : usage.total_tokens;
  const pct =
    effectiveWindow > 0
      ? Math.min(100, Math.max(0, Math.round((used / effectiveWindow) * 10000) / 100))
      : Math.min(100, Math.max(0, usage.usage_percent || 0));

  return {
    ...usage,
    used_tokens: used,
    context_window_size: effectiveWindow,
    raw_context_window_size: rawWindow,
    usage_percent: pct,
  };
}

export function mergeContextUsage(current: ContextUsage | null, incoming: ContextUsage): ContextUsage {
  if (!current) return normalizeContextUsage(incoming);
  const candidateWindow =
    incoming.context_window_size > 0 ? incoming.context_window_size : current.context_window_size;
  const effectiveWindow =
    candidateWindow > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
      ? EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
      : candidateWindow;
  const rawIncoming =
    incoming.raw_context_window_size > 0
      ? incoming.raw_context_window_size
      : incoming.context_window_size > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
        ? incoming.context_window_size
        : 0;
  const rawCurrent =
    current.raw_context_window_size > 0
      ? current.raw_context_window_size
      : current.context_window_size > EFFECTIVE_MAX_CONTEXT_WINDOW_TOKENS
        ? current.context_window_size
        : 0;
  const rawWindow = rawIncoming > 0 ? rawIncoming : rawCurrent;

  const hasBreakdown =
    incoming.input_tokens > 0 ||
    incoming.output_tokens > 0 ||
    incoming.cached_read_tokens > 0 ||
    incoming.cached_write_tokens > 0 ||
    incoming.thought_tokens > 0 ||
    incoming.total_tokens > 0;

  const inputTokens = hasBreakdown ? incoming.input_tokens : current.input_tokens;
  const outputTokens = hasBreakdown ? incoming.output_tokens : current.output_tokens;
  const cachedReadTokens = hasBreakdown ? incoming.cached_read_tokens : current.cached_read_tokens;
  const cachedWriteTokens = hasBreakdown ? incoming.cached_write_tokens : current.cached_write_tokens;
  const thoughtTokens = hasBreakdown ? incoming.thought_tokens : current.thought_tokens;
  const totalTokens = hasBreakdown ? incoming.total_tokens : current.total_tokens;
  const used =
    incoming.used_tokens > 0
      ? incoming.used_tokens
      : current.used_tokens > 0
        ? current.used_tokens
        : totalTokens;

  const pct =
    effectiveWindow > 0
      ? Math.min(100, Math.max(0, Math.round((used / effectiveWindow) * 10000) / 100))
      : incoming.usage_percent > 0
        ? Math.min(100, Math.max(0, incoming.usage_percent))
        : Math.min(100, Math.max(0, current.usage_percent));

  return {
    used_tokens: used,
    context_window_size: effectiveWindow,
    raw_context_window_size: rawWindow,
    usage_percent: pct,
    input_tokens: inputTokens,
    output_tokens: outputTokens,
    cached_read_tokens: cachedReadTokens,
    cached_write_tokens: cachedWriteTokens,
    thought_tokens: thoughtTokens,
    total_tokens: totalTokens,
    updated_at: incoming.updated_at || current.updated_at,
  };
}

export function formatTokenCount(tokens: number): string {
  const safe = Math.max(0, Math.floor(tokens || 0));
  if (safe >= 1_000_000) {
    const v = safe / 1_000_000;
    const str = (v >= 10 ? v.toFixed(1) : v.toFixed(2)).replace(/\.?0+$/, '');
    return `${str}M`;
  }
  if (safe >= 1_000) {
    const v = safe / 1_000;
    const str = v >= 100 ? v.toFixed(0) : v.toFixed(1).replace(/\.?0+$/, '');
    return `${str}K`;
  }
  return String(safe);
}

export function formatBytes(bytes: number): string {
  const safe = Math.max(0, bytes || 0);
  if (safe < 1024) return `${safe} B`;
  if (safe < 1024 * 1024) return `${(safe / 1024).toFixed(1)} KB`;
  return `${(safe / (1024 * 1024)).toFixed(1)} MB`;
}

export function formatRelativeTime(iso: string): string {
  if (!iso || iso.startsWith('0001-')) return '';
  const ts = Date.parse(iso);
  if (Number.isNaN(ts)) return '';
  const diffSec = Math.floor((Date.now() - ts) / 1000);
  if (diffSec < 45) return 'just now';
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)}m ago`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)}h ago`;
  const days = Math.floor(diffSec / 86400);
  if (days < 7) return `${days}d ago`;
  return new Date(ts).toLocaleDateString();
}

export function formatCountdown(iso: string): string {
  if (!iso) return '';
  const ts = Date.parse(iso);
  if (Number.isNaN(ts)) return iso;
  const diffMs = ts - Date.now();
  if (diffMs <= 0) return 'now';
  const totalMin = Math.floor(diffMs / 60000);
  const days = Math.floor(totalMin / (60 * 24));
  const hours = Math.floor((totalMin % (60 * 24)) / 60);
  const mins = totalMin % 60;
  if (days > 0) return `${days}d ${hours}h`;
  if (hours > 0) return `${hours}h ${mins}m`;
  return `${mins}m`;
}

export function exportSessionAsMarkdown(session: SessionSummary, items: ChatItem[]): string {
  const lines: string[] = [
    `# ${session.title || `Session ${session.session_id.slice(0, 8)}`}`,
    '',
    `- **Session ID**: \`${session.session_id}\``,
    `- **Workspace**: \`${session.cwd || 'No Project'}\``,
    `- **Model**: \`${session.model || 'default'}\``,
    '',
    '---',
    '',
  ];

  for (const item of items) {
    switch (item.kind) {
      case 'user_message':
        lines.push('## User', '', item.text, '');
        break;
      case 'agent_message':
        lines.push('## Antigravity', '', item.text, '');
        break;
      case 'thought_block':
        lines.push('<details><summary>Thinking</summary>', '', item.text, '', '</details>', '');
        break;
      case 'tool_call':
        lines.push(
          `> **Tool**: \`${item.toolName}\` (${item.status}) — ${item.title || item.inputSummary}`,
          ''
        );
        break;
      case 'plan_card':
        lines.push('### Plan', '');
        for (const s of item.steps) {
          const check = ['completed', 'done', 'finished'].includes(s.status.toLowerCase()) ? 'x' : ' ';
          lines.push(`- [${check}] ${s.title}`);
        }
        lines.push('');
        break;
      case 'diff_snippet':
        lines.push(`### Diff: \`${item.path}\``, '', '```diff', item.unifiedDiff, '```', '');
        break;
      case 'error_notice':
        lines.push(`> **Error (${item.errorCode})**: ${item.message}`, '');
        break;
      case 'system_notice':
        lines.push(`*${item.message}*`, '');
        break;
    }
  }

  return lines.join('\n');
}

export function downloadTextFile(filename: string, content: string, mime = 'text/plain;charset=utf-8') {
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  URL.revokeObjectURL(url);
}
