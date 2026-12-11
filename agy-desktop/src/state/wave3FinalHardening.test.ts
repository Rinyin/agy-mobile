import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { bridgeClient } from '../api/bridgeClient';
import * as tauri from '../api/tauri';
import { exportSessionWithFallback, redactExportText } from '../lib/sessionExport';
import type { ChatItem, ManagedServer, SessionReadResponse, SessionSummary } from '../types/models';
import { mergeSessionReadFields, resetReadCursorTracking, useAppStore } from './useAppStore';

function session(fields: Partial<SessionSummary> = {}): SessionSummary {
  return {
    session_id: 's', project_id: 'p', cwd: '/workspace', pool: 'standard', title: 'Session',
    status: 'idle', model: 'upstream-model', thinking_level: '', mode: 'default',
    subagent_count: 0, running_subagent_count: 0, has_swarm: false,
    swarm_working_count: 0, swarm_member_count: 0, created_at: '', updated_at: '', ...fields,
  };
}

function server(): ManagedServer {
  return {
    id: 'local', isLocal: true, name: 'Local', baseUrl: 'http://127.0.0.1:18787', remoteUrl: '',
    token: 'fixture-token', bypassProxy: true, pairingUri: '', connectionState: 'connected',
    latencyMs: 1, platform: 'windows', info: null, proxyStatus: null, lastAckedSeq: 0, error: null,
  };
}

function readResponse(seq: number): SessionReadResponse {
  return {
    session_id: 's', latest_seq: seq, last_read_seq: seq, has_unread: false,
    pending_permission_count: 0, attention_state: 'idle',
  };
}

describe('Wave 3 export and read-state hardening', () => {
  beforeEach(() => {
    useAppStore.getState().dispose();
    resetReadCursorTracking();
    vi.spyOn(tauri, 'bridgeWsDisconnect').mockResolvedValue(undefined);
    vi.spyOn(tauri, 'updateTrayBadge').mockResolvedValue(undefined);
    useAppStore.setState({
      demoMode: false, servers: [server()], sessionsByServer: {}, unreadBySession: {},
      chatItemsBySession: {}, activeServerId: 'local', activeSessionId: null,
    });
  });

  afterEach(() => {
    useAppStore.getState().dispose();
    vi.restoreAllMocks();
  });

  it.each([
    '~/.gemini/home-secret.txt', '%USERPROFILE%\\.gemini\\profile-secret.txt',
    '/home/test/.gemini/posix-secret.txt', 'C:\\Users\\Test\\.GEMINI.\\windows-secret.txt',
    'sub/.gemini/nested-secret.txt', '.gemini/relative-secret.txt',
    'sub\\.GeMiNi. \\ntfs-secret.txt',
  ])('redacts forbidden path text without filesystem access: %s', (path) => {
    expect(redactExportText(`before ${path} after`)).toBe('before [REDACTED_PATH] after');
  });

  it('redacts URL userinfo and case-insensitive bearer values while preserving prefixes', () => {
    expect(redactExportText('http://user:password@proxy:8080 Authorization: bEaReR secret_tok; BEARER other_tok'))
      .toBe('http://[REDACTED]@proxy:8080 Authorization: bEaReR [REDACTED]; BEARER [REDACTED]');
    expect(redactExportText('/repo/.gemini.txt safe')).toBe('/repo/.gemini.txt safe');
    expect(redactExportText('http://user:pass@word@proxy:8080')).toBe('http://[REDACTED]@proxy:8080');
    expect(redactExportText('before "C:\\Users\\Test User\\.gemini\\quoted-secret.txt" after'))
      .toBe('before "[REDACTED_PATH]" after');
  });

  it.each(['markdown', 'json'] as const)('redacts every local %s export field after stream assembly', async (format) => {
    const splitProxy = ['http://user:pass', 'word@proxy:8080'].join('');
    const splitBearer = ['Bearer ', 'split_token'].join('');
    const common = { seq: 1, timestamp: '' };
    const items: ChatItem[] = [
      { ...common, kind: 'user_message', id: 'u', turnId: '', text: splitProxy, attachments: [] },
      { ...common, kind: 'agent_message', id: 'a', text: splitBearer, isStreaming: false },
      { ...common, kind: 'thought_block', id: 't', text: 'Authorization: Bearer thought_token', isStreaming: false },
      { ...common, kind: 'tool_call', id: 'tool', toolCallId: 'call', toolName: 'Bearer tool_token',
        title: '~/.gemini/tool-secret.txt', inputSummary: splitProxy, output: '%USERPROFILE%\\.gemini\\result-secret.txt',
        status: 'completed', diffPreview: null },
      { ...common, kind: 'error_notice', id: 'e', errorCode: 'Bearer error_code_token',
        message: 'C:\\Users\\Test\\.GEMINI.\\error-secret.txt' },
      { ...common, kind: 'diff_snippet', id: 'd', path: 'sub/.gemini/diff-secret.txt', unifiedDiff: splitBearer },
    ];
    const result = await exportSessionWithFallback({
      server: null, demoMode: true, session: session({ title: 'Bearer title_token',
        cwd: '/home/test/.gemini/workspace-secret.txt', model: splitProxy }), localItems: items, format,
    });
    for (const secret of ['password', 'split_token', 'thought_token', 'tool_token', 'error_code_token',
      'title_token', 'tool-secret', 'result-secret', 'error-secret', 'diff-secret', 'workspace-secret', '.gemini']) {
      expect(result.content.toLowerCase()).not.toContain(secret.toLowerCase());
      expect(result.filename).not.toContain(secret);
    }
    expect(result.content).toContain('[REDACTED]');
    expect(result.content).toContain('[REDACTED_PATH]');
    if (format === 'json') expect(JSON.parse(result.content).items).toHaveLength(items.length);
  });

  it('merges the 100/40 and 90/90 cursors monotonically and preserves unread completion', () => {
    const current = session({ latest_seq: 100, last_read_seq: 40, has_unread: true, attention_state: 'unread_done' });
    const merged = mergeSessionReadFields(current, readResponse(90));
    expect(merged).toMatchObject({ latest_seq: 100, last_read_seq: 90, has_unread: true, attention_state: 'unread_done' });
    expect(mergeSessionReadFields(merged, readResponse(100)))
      .toMatchObject({ latest_seq: 100, last_read_seq: 100, has_unread: false, attention_state: 'idle' });
    expect(mergeSessionReadFields(merged, readResponse(20))).toBe(merged);
  });

  it.each(['permission_pending', 'running', 'error'] as const)('preserves %s attention when read catches up', (attention) => {
    expect(mergeSessionReadFields(session({ latest_seq: 100, attention_state: attention }), readResponse(100)))
      .toMatchObject({ has_unread: false, attention_state: attention });
  });

  it('retains a newer completion and local unread flag when an older REST acknowledgement arrives', async () => {
    let finish!: (value: SessionReadResponse) => void;
    vi.spyOn(bridgeClient, 'markSessionRead').mockImplementation(() => new Promise((resolve) => { finish = resolve; }));
    useAppStore.setState({ sessionsByServer: { local: [session({ latest_seq: 90, last_read_seq: 40 })] } });
    const pending = useAppStore.getState().markSessionRead('local', 's', { immediate: true });
    useAppStore.setState({
      sessionsByServer: { local: [session({ latest_seq: 100, last_read_seq: 40, has_unread: true, attention_state: 'unread_done' })] },
      unreadBySession: { 'local::s': true },
    });
    finish(readResponse(90));
    await pending;
    expect(useAppStore.getState().sessionsByServer.local?.[0])
      .toMatchObject({ latest_seq: 100, last_read_seq: 90, has_unread: true, attention_state: 'unread_done' });
    expect(useAppStore.getState().unreadBySession['local::s']).toBe(true);
  });

  it('does not regress read state when two REST acknowledgements complete in reverse order', async () => {
    const finish: ((value: SessionReadResponse) => void)[] = [];
    vi.spyOn(bridgeClient, 'markSessionRead').mockImplementation(() => new Promise((resolve) => { finish.push(resolve); }));
    useAppStore.setState({ sessionsByServer: { local: [session({ latest_seq: 10, last_read_seq: 0 })] } });
    const first = useAppStore.getState().markSessionRead('local', 's', { immediate: true });
    useAppStore.setState({ sessionsByServer: { local: [session({ latest_seq: 20, last_read_seq: 10 })] } });
    const second = useAppStore.getState().markSessionRead('local', 's', { immediate: true });
    finish[1](readResponse(20));
    await second;
    finish[0](readResponse(10));
    await first;
    expect(useAppStore.getState().sessionsByServer.local?.[0])
      .toMatchObject({ latest_seq: 20, last_read_seq: 20, has_unread: false, attention_state: 'idle' });
  });

  it('discards a pre-reset REST read acknowledgement after the read generation is invalidated', async () => {
    let finish!: (value: SessionReadResponse) => void;
    vi.spyOn(bridgeClient, 'markSessionRead').mockImplementation(() => new Promise((resolve) => { finish = resolve; }));
    useAppStore.setState({ sessionsByServer: { local: [session({ latest_seq: 100, last_read_seq: 40 })] } });
    const pending = useAppStore.getState().markSessionRead('local', 's', { immediate: true });
    resetReadCursorTracking('local');
    useAppStore.setState({ sessionsByServer: { local: [session({ latest_seq: 10, last_read_seq: 0 })] } });
    finish(readResponse(100));
    await pending;
    expect(useAppStore.getState().sessionsByServer.local?.[0]).toMatchObject({ latest_seq: 10, last_read_seq: 0 });
  });
});
