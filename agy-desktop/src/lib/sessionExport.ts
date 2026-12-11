import { BridgeApiError, bridgeClient, type BridgeTarget } from '../api/bridgeClient';
import type { ChatItem, SessionSummary, ToastNotice } from '../types/models';
import { downloadTextFile, exportSessionAsMarkdown } from '../utils/format';

export type SessionExportFormat = 'markdown' | 'json';

export function sanitizeExportFilename(
  title: string | undefined,
  sessionId: string,
  ext: 'md' | 'json'
): string {
  const fallback = sessionId.slice(0, 8) || 'session';
  const raw = (title || fallback).trim();
  const safe = raw
    .replace(/[<>:"/\\|?*\x00-\x1f]+/g, '_')
    .replace(/\s+/g, '_')
    .replace(/^[._]+|[._]+$/g, '')
    .slice(0, 64);
  return `${safe || fallback}.${ext}`;
}

function getHttpStatus(err: unknown): number {
  if (err instanceof BridgeApiError) return err.status;
  if (err && typeof err === 'object' && 'status' in err) {
    const s = (err as { status?: unknown }).status;
    if (typeof s === 'number') return s;
  }
  return 0;
}

function buildLocalExport(
  session: SessionSummary,
  localItems: ChatItem[],
  format: SessionExportFormat
): { content: string; contentType: string } {
  if (format === 'json') {
    return {
      content: JSON.stringify({ session, items: localItems }, null, 2),
      contentType: 'application/json;charset=utf-8',
    };
  }
  return {
    content: exportSessionAsMarkdown(session, localItems),
    contentType: 'text/markdown;charset=utf-8',
  };
}

/**
 * Exports a session using the canonical read-only bridge endpoint
 * `GET /api/v1/sessions/{id}/export?format=markdown|json` for full durable history,
 * falling back to client-side formatting in demo mode or against older v0.7.x bridges
 * returning HTTP 404 / 405 / 501.
 */
export async function exportSessionWithFallback(opts: {
  server: BridgeTarget | null | undefined;
  demoMode: boolean;
  session: SessionSummary;
  localItems: ChatItem[];
  loadLocalItems?: () => Promise<ChatItem[]>;
  format: SessionExportFormat;
}): Promise<{ content: string; contentType: string; filename: string; source: 'server' | 'local' }> {
  const ext = opts.format === 'json' ? 'json' : 'md';
  const filename = sanitizeExportFilename(opts.session.title, opts.session.session_id, ext);

  if (!opts.demoMode && opts.server?.baseUrl) {
    try {
      const remote = await bridgeClient.exportSession(
        {
          id: opts.server.id,
          baseUrl: opts.server.baseUrl,
          token: opts.server.token,
          bypassProxy: opts.server.bypassProxy,
        },
        opts.session.session_id,
        opts.format
      );
      return {
        content: remote.content,
        contentType: remote.contentType,
        filename,
        source: 'server',
      };
    } catch (err) {
      const status = getHttpStatus(err);
      if (status !== 404 && status !== 405 && status !== 501) {
        throw err;
      }
    }
  }

  let items = opts.localItems;
  if (items.length === 0 && opts.loadLocalItems) {
    items = await opts.loadLocalItems();
  }
  const local = buildLocalExport(opts.session, items, opts.format);
  return {
    content: local.content,
    contentType: local.contentType,
    filename,
    source: 'local',
  };
}

export async function downloadSessionExport(opts: {
  server: BridgeTarget | null | undefined;
  demoMode: boolean;
  session: SessionSummary;
  localItems: ChatItem[];
  loadLocalItems?: () => Promise<ChatItem[]>;
  format: SessionExportFormat;
  pushToast: (toast: Omit<ToastNotice, 'id'>) => void;
}): Promise<boolean> {
  const formatLabel = opts.format === 'json' ? 'JSON' : 'Markdown';
  try {
    const result = await exportSessionWithFallback(opts);
    downloadTextFile(result.filename, result.content, result.contentType);
    opts.pushToast({
      kind: 'success',
      title: `已导出 ${formatLabel}`,
      detail:
        result.source === 'local' && !opts.demoMode
          ? `${result.filename}（当前 Bridge 版本较旧，已导出本地已加载记录）`
          : result.filename,
    });
    return true;
  } catch (err) {
    opts.pushToast({
      kind: 'error',
      title: `导出 ${formatLabel} 失败`,
      detail: (err as Error)?.message || '请稍后重试',
    });
    return false;
  }
}
