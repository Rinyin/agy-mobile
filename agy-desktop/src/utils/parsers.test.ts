import { describe, expect, it } from 'vitest';
import { normalizePermission } from '../api/bridgeClient';
import { buildSplitDiffRows, parseUnifiedDiff } from './diffParser';
import {
  detectMentionTrigger,
  detectSlashTrigger,
  filterMentionPaths,
  filterSlashCommands,
} from './mentionFilter';
import {
  buildPairingUri,
  classifyEndpointKind,
  isForbiddenGeminiPath,
  isPrivateOrMeshHost,
  normalizeBaseUrl,
  parsePairingUri,
} from './pairing';

describe('Pairing URI & Security Guards', () => {
  it('parses valid agybridge://v1/pair URIs', () => {
    const res = parsePairingUri(
      'agybridge://v1/pair?name=ubuntu-dev&url=http%3A%2F%2F100.64.0.10%3A8787&token=agyb_secret123'
    );
    expect(res.ok).toBe(true);
    if (res.ok) {
      expect(res.value.name).toBe('ubuntu-dev');
      expect(res.value.baseUrl).toBe('http://100.64.0.10:8787');
      expect(res.value.token).toBe('agyb_secret123');
    }
  });

  it('rejects invalid schemes, missing tokens, and embedded credentials', () => {
    expect(parsePairingUri('http://100.64.0.10:8787').ok).toBe(false);
    expect(parsePairingUri('agybridge://v1/pair?url=http://100.64.0.10:8787').ok).toBe(false);
    expect(normalizeBaseUrl('http://user:pass@100.64.0.10:8787').ok).toBe(false);
  });

  it('classifies Tailscale/LAN/loopback hosts and builds canonical pairing URIs', () => {
    expect(isPrivateOrMeshHost('100.64.18.42')).toBe(true);
    expect(isPrivateOrMeshHost('192.168.1.25')).toBe(true);
    expect(isPrivateOrMeshHost('127.0.0.1')).toBe(true);
    expect(isPrivateOrMeshHost('devbox.tailnet.ts.net')).toBe(true);
    expect(isPrivateOrMeshHost('8.8.8.8')).toBe(false);

    expect(classifyEndpointKind('http://100.64.18.42:8787')).toBe('Tailscale');
    expect(classifyEndpointKind('http://192.168.1.50:8787')).toBe('LAN');
    expect(classifyEndpointKind('http://127.0.0.1:18787')).toBe('Local');

    const built = buildPairingUri('Workstation-Win11', 'http://192.168.1.50:8787/', 'agyb_lan_tok');
    const parsed = parsePairingUri(built);
    expect(parsed.ok).toBe(true);
    if (parsed.ok) {
      expect(parsed.value.name).toBe('Workstation-Win11');
      expect(parsed.value.baseUrl).toBe('http://192.168.1.50:8787');
      expect(parsed.value.token).toBe('agyb_lan_tok');
    }
  });

  it('blocks ~/.gemini and Windows .GEMINI paths case-insensitively', () => {
    expect(isForbiddenGeminiPath('C:\\Users\\Rinyi\\.gemini')).toBe(true);
    expect(isForbiddenGeminiPath('C:\\Users\\Rinyi\\.GEMINI\\oauth.json')).toBe(true);
    expect(isForbiddenGeminiPath('/home/user/.gemini/settings.json')).toBe(true);
    expect(isForbiddenGeminiPath('C:\\Users\\Rinyi\\dev\\gemini-app')).toBe(false);
  });
});

describe('Permission Grading (Fail-Closed HIGH)', () => {
  it('defaults missing or unrecognized risk levels to high', () => {
    const missing = normalizePermission({ req_id: 'r1', tool_name: 'run_command' }, 'local');
    expect(missing.risk_level).toBe('high');

    const unknown = normalizePermission({ req_id: 'r2', risk_level: 'medium' }, 'local');
    expect(unknown.risk_level).toBe('high');

    const low = normalizePermission({ req_id: 'r3', risk_level: 'low' }, 'local');
    expect(low.risk_level).toBe('low');
  });
});

describe('Slash & @Mention Autocomplete Filters', () => {
  it('detects and filters slash commands at line start', () => {
    expect(detectSlashTrigger('/com', 4)).toEqual({ query: 'com', startIndex: 0, endIndex: 4 });
    expect(detectSlashTrigger('hello /com', 10)).toBeNull();
    expect(detectSlashTrigger('/compact now', 12)).toBeNull();

    const filtered = filterSlashCommands(
      [{ name: 'review', description: 'Review diff', source: 'session' }],
      'co'
    );
    expect(filtered.some((c) => c.name === 'compact')).toBe(true);
  });

  it('detects and ranks @file workspace mentions', () => {
    const tr = detectMentionTrigger('Check @sysp', 11);
    expect(tr).toEqual({ query: 'sysp', startIndex: 6, endIndex: 11 });

    const matches = filterMentionPaths(
      ['README.md', 'agy-bridge/internal/sysproxy/sysproxy_windows.go', 'docs/proxy.md'],
      'sysp'
    );
    expect(matches[0]).toBe('agy-bridge/internal/sysproxy/sysproxy_windows.go');
  });
});

describe('Unified & Split Diff Parser', () => {
  it('parses file headers, counts, hunks, and split rows cleanly', () => {
    const files = parseUnifiedDiff(`diff --git a/src/a.ts b/src/a.ts
--- a/src/a.ts
+++ b/src/a.ts
@@ -1,3 +1,3 @@
 const a = 1;
-const b = 2;
+const b = 3;
 export { a, b };`);

    expect(files).toHaveLength(1);
    expect(files[0].path).toBe('src/a.ts');
    expect(files[0].additions).toBe(1);
    expect(files[0].deletions).toBe(1);
    const split = buildSplitDiffRows(files[0].hunks[0]);
    expect(split.some((r) => r.left?.type === 'delete' && r.right?.type === 'add')).toBe(true);
  });
});
