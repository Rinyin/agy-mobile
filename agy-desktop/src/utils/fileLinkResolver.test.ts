import { describe, expect, it } from 'vitest';
import type { ProjectSummary } from '../types/models';
import {
  classifyMarkdownHref,
  findProjectIdForCwd,
  hasForbiddenGeminiSegment,
  markdownUrlTransform,
  parseLineRangeAnchor,
  resolveFileLink,
} from './fileLinkResolver';

const WIN_PROJECTS: ProjectSummary[] = [
  {
    id: 'proj_docs',
    name: 'Documents',
    path: 'C:\\Users\\Rinyi\\Documents',
    git_branch: 'main',
    dirty_count: 0,
    active_sessions: 0,
  },
  {
    id: 'proj_agy',
    name: 'agy-mobile',
    path: 'C:\\Users\\Rinyi\\Documents\\agy-mobile',
    git_branch: 'dev',
    dirty_count: 2,
    active_sessions: 1,
  },
  {
    id: 'proj_space',
    name: 'My Space App',
    path: 'D:\\Work Projects\\My Space App\\',
    git_branch: 'main',
    dirty_count: 0,
    active_sessions: 0,
  },
  {
    id: 'proj_gemini_app',
    name: 'gemini-app',
    path: 'C:\\Users\\Rinyi\\dev\\gemini-app',
    git_branch: 'main',
    dirty_count: 0,
    active_sessions: 0,
  },
];

const UNIX_PROJECTS: ProjectSummary[] = [
  {
    id: 'proj_home',
    name: 'dev',
    path: '/home/dev',
    git_branch: 'main',
    dirty_count: 0,
    active_sessions: 0,
  },
  {
    id: 'proj_eval',
    name: 'eval-harness',
    path: '/home/dev/eval-harness',
    git_branch: 'main',
    dirty_count: 1,
    active_sessions: 1,
  },
];

describe('markdownUrlTransform & classifyMarkdownHref', () => {
  it('allows file:// and Windows drive paths on <a href> while blocking them on <img> and blocking unsafe schemes', () => {
    const aNode = { tagName: 'a' };
    const imgNode = { tagName: 'img' };

    expect(
      markdownUrlTransform('file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md', 'href', aNode)
    ).toBe('file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md');
    expect(markdownUrlTransform('C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md', 'href', aNode)).toBe(
      'C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md'
    );
    expect(markdownUrlTransform('https://antigravity.google/terms', 'href', aNode)).toBe(
      'https://antigravity.google/terms'
    );
    expect(markdownUrlTransform('./src/App.tsx#L10-L20', 'href', aNode)).toBe(
      './src/App.tsx#L10-L20'
    );

    // Must NEVER allow file:// on <img src>
    expect(markdownUrlTransform('file:///C:/Users/Rinyi/secret.png', 'src', imgNode)).toBe('');
    expect(markdownUrlTransform('C:/Users/Rinyi/secret.png', 'src', imgNode)).toBe('');

    // Must strip dangerous schemes fail-closed
    expect(markdownUrlTransform('javascript:alert(1)', 'href', aNode)).toBe('');
    expect(markdownUrlTransform('JAVASCRIPT:alert(1)', 'href', aNode)).toBe('');
    expect(markdownUrlTransform('java\tscript:alert(1)', 'href', aNode)).toBe('');
    expect(markdownUrlTransform('data:text/html,<script>alert(1)</script>', 'href', aNode)).toBe('');
    expect(markdownUrlTransform('vbscript:msgbox(1)', 'href', aNode)).toBe('');
    expect(markdownUrlTransform('//evil.example.com/payload', 'href', aNode)).toBe('');
  });

  it('classifies external, anchor, unsafe, and file links accurately', () => {
    expect(classifyMarkdownHref('https://antigravity.google')).toEqual({
      kind: 'external',
      href: 'https://antigravity.google',
      externalTargetBlank: true,
    });
    expect(classifyMarkdownHref('http://localhost:8787')).toEqual({
      kind: 'external',
      href: 'http://localhost:8787',
      externalTargetBlank: true,
    });
    expect(classifyMarkdownHref('mailto:dev@example.com')).toEqual({
      kind: 'external',
      href: 'mailto:dev@example.com',
      externalTargetBlank: false,
    });
    expect(classifyMarkdownHref('#section-2')).toEqual({
      kind: 'anchor',
      href: '#section-2',
    });
    expect(classifyMarkdownHref('file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md')).toEqual({
      kind: 'file',
      href: 'file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md',
    });
    expect(classifyMarkdownHref('AGENTS.md#L10-L20')).toEqual({
      kind: 'file',
      href: 'AGENTS.md#L10-L20',
    });
    expect(classifyMarkdownHref('javascript:alert(1)').kind).toBe('unsafe');
    expect(classifyMarkdownHref('').kind).toBe('unsafe');
  });
});

describe('parseLineRangeAnchor', () => {
  it('parses single-line, ranged, column-suffixed, and reversed anchors', () => {
    expect(parseLineRangeAnchor('#L10')).toEqual({ startLine: 10, endLine: 10 });
    expect(parseLineRangeAnchor('L10-L20')).toEqual({ startLine: 10, endLine: 20 });
    expect(parseLineRangeAnchor('#L10-20')).toEqual({ startLine: 10, endLine: 20 });
    expect(parseLineRangeAnchor('#l12-l18')).toEqual({ startLine: 12, endLine: 18 });
    expect(parseLineRangeAnchor('#L25-L15')).toEqual({ startLine: 15, endLine: 25 });
    expect(parseLineRangeAnchor('#L10C4-L20C12')).toEqual({ startLine: 10, endLine: 20 });

    expect(parseLineRangeAnchor('#L0')).toBeNull();
    expect(parseLineRangeAnchor('#overview')).toBeNull();
    expect(parseLineRangeAnchor('')).toBeNull();
  });
});

describe('resolveFileLink — Windows, Unix, URL decoding, anchors, and boundaries', () => {
  it('resolves Windows file:/// URIs with case-insensitive drive/path, slashes, and longest-prefix matching', () => {
    const res1 = resolveFileLink('file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md', {
      projects: WIN_PROJECTS,
    });
    expect(res1).toEqual({
      kind: 'resolved',
      projectId: 'proj_agy',
      projectName: 'agy-mobile',
      relativePath: 'AGENTS.md',
      lineRange: null,
      rawHref: 'file:///C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md',
    });

    // Lowercase drive letter + mixed casing + line range anchor preserves relative path casing
    const res2 = resolveFileLink(
      'file:///c:/users/rinyi/DOCUMENTS/AGY-MOBILE/agy-desktop/src/components/RightPane.tsx#L10-L20',
      { projects: WIN_PROJECTS }
    );
    expect(res2).toEqual({
      kind: 'resolved',
      projectId: 'proj_agy',
      projectName: 'agy-mobile',
      relativePath: 'agy-desktop/src/components/RightPane.tsx',
      lineRange: { startLine: 10, endLine: 20 },
      rawHref:
        'file:///c:/users/rinyi/DOCUMENTS/AGY-MOBILE/agy-desktop/src/components/RightPane.tsx#L10-L20',
    });

    // Backslashes, 2-slash Windows variant, localhost authority, and \\?\ verbatim prefix
    const resBackslash = resolveFileLink(
      'file:///C:\\Users\\Rinyi\\Documents\\agy-mobile\\README.md#L5',
      { projects: WIN_PROJECTS }
    );
    expect(resBackslash.kind).toBe('resolved');
    if (resBackslash.kind === 'resolved') {
      expect(resBackslash.projectId).toBe('proj_agy');
      expect(resBackslash.relativePath).toBe('README.md');
      expect(resBackslash.lineRange).toEqual({ startLine: 5, endLine: 5 });
    }

    const resTwoSlash = resolveFileLink('file://C:/Users/Rinyi/Documents/agy-mobile/DESIGN_SPEC.md', {
      projects: WIN_PROJECTS,
    });
    expect(resTwoSlash.kind).toBe('resolved');
    if (resTwoSlash.kind === 'resolved') {
      expect(resTwoSlash.projectId).toBe('proj_agy');
      expect(resTwoSlash.relativePath).toBe('DESIGN_SPEC.md');
    }

    const resLocalhost = resolveFileLink(
      'file://localhost/C:/Users/Rinyi/Documents/agy-mobile/AGENTS.md',
      { projects: WIN_PROJECTS }
    );
    expect(resLocalhost.kind).toBe('resolved');

    const resVerbatim = resolveFileLink(
      'file:///\\\\?\\C:\\Users\\Rinyi\\Documents\\agy-mobile\\AGENTS.md',
      { projects: WIN_PROJECTS }
    );
    expect(resVerbatim.kind).toBe('resolved');
    if (resVerbatim.kind === 'resolved') {
      expect(resVerbatim.projectId).toBe('proj_agy');
      expect(resVerbatim.relativePath).toBe('AGENTS.md');
    }
  });

  it('decodes %20 spaces, %3A drive colons, %23 literal hashes, and UTF-8 filenames', () => {
    const res = resolveFileLink(
      'file:///D%3A/Work%20Projects/My%20Space%20App/docs/%E6%B5%8B%E8%AF%95%20%231.md#L12-L18',
      { projects: WIN_PROJECTS }
    );
    expect(res).toEqual({
      kind: 'resolved',
      projectId: 'proj_space',
      projectName: 'My Space App',
      relativePath: 'docs/测试 #1.md',
      lineRange: { startLine: 12, endLine: 18 },
      rawHref:
        'file:///D%3A/Work%20Projects/My%20Space%20App/docs/%E6%B5%8B%E8%AF%95%20%231.md#L12-L18',
    });
  });

  it('resolves Unix file:/// URIs with case-sensitive longest-prefix matching', () => {
    const res = resolveFileLink('file:///home/dev/eval-harness/src/run%20eval.py#L42', {
      projects: UNIX_PROJECTS,
    });
    expect(res).toEqual({
      kind: 'resolved',
      projectId: 'proj_eval',
      projectName: 'eval-harness',
      relativePath: 'src/run eval.py',
      lineRange: { startLine: 42, endLine: 42 },
      rawHref: 'file:///home/dev/eval-harness/src/run%20eval.py#L42',
    });

    // Unix matching is case-sensitive
    const wrongCase = resolveFileLink('file:///Home/dev/eval-harness/src/run.py', {
      projects: UNIX_PROJECTS,
    });
    expect(wrongCase.kind).toBe('outside_workspace');
  });

  it('enforces strict path boundary checks so sibling directories never match', () => {
    const onlyAgy = WIN_PROJECTS.filter((p) => p.id === 'proj_agy');
    const sibling = resolveFileLink('file:///C:/Users/Rinyi/Documents/agy-mobile-evil/AGENTS.md', {
      projects: onlyAgy,
    });
    expect(sibling.kind).toBe('outside_workspace');
    if (sibling.kind === 'outside_workspace') {
      expect(sibling.reason).toBe('not_in_registered_projects');
    }

    // Project root directory itself is not a previewable file
    const dirRoot = resolveFileLink('file:///C:/Users/Rinyi/Documents/agy-mobile/', {
      projects: onlyAgy,
    });
    expect(dirRoot.kind).toBe('outside_workspace');
    if (dirRoot.kind === 'outside_workspace') {
      expect(dirRoot.reason).toBe('directory_path');
    }
  });

  it('resolves relative workspace file paths against activeProjectId and rejects when none is active', () => {
    const rel = resolveFileLink('./agy-desktop/src/components/MarkdownBlock.tsx#L15-L30', {
      projects: WIN_PROJECTS,
      activeProjectId: 'proj_agy',
    });
    expect(rel).toEqual({
      kind: 'resolved',
      projectId: 'proj_agy',
      projectName: 'agy-mobile',
      relativePath: 'agy-desktop/src/components/MarkdownBlock.tsx',
      lineRange: { startLine: 15, endLine: 30 },
      rawHref: './agy-desktop/src/components/MarkdownBlock.tsx#L15-L30',
    });

    const noProj = resolveFileLink('AGENTS.md', {
      projects: WIN_PROJECTS,
      activeProjectId: null,
    });
    expect(noProj.kind).toBe('outside_workspace');
    if (noProj.kind === 'outside_workspace') {
      expect(noProj.reason).toBe('no_active_project');
    }

    // Absolute Unix path outside workspace must NOT fall back to relative resolution
    const etcPasswd = resolveFileLink('/etc/passwd', {
      projects: WIN_PROJECTS,
      activeProjectId: 'proj_agy',
    });
    expect(etcPasswd.kind).toBe('outside_workspace');
  });

  it('matches session cwd to the deepest registered project', () => {
    expect(findProjectIdForCwd('C:\\Users\\Rinyi\\Documents\\agy-mobile', WIN_PROJECTS)).toBe(
      'proj_agy'
    );
    expect(findProjectIdForCwd('C:\\Users\\Rinyi\\.gemini', WIN_PROJECTS)).toBeNull();
  });
});

describe('resolveFileLink — Mandatory Google Antigravity ToS & Security Gate', () => {
  it('blocks .gemini in all case, NTFS trailing-dot/space, ADS, verbatim, and percent-encoded variants', () => {
    const forbiddenInputs = [
      'file:///C:/Users/Rinyi/.gemini/oauth_creds.json',
      'file:///C:/Users/Rinyi/.GEMINI/antigravity/settings.json',
      'file:///C:/Users/Rinyi/.GeMiNi/config.json',
      'file:///C:/Users/Rinyi/.gemini./oauth_creds.json',
      'file:///C:/Users/Rinyi/.gemini.../oauth_creds.json',
      'file:///C:/Users/Rinyi/.gemini%20/oauth_creds.json',
      'file:///C:/Users/Rinyi/.gemini.%20./oauth_creds.json',
      'file:///C:/Users/Rinyi/%2egemini/oauth_creds.json',
      'file:///C:/Users/Rinyi/%2e%67emini%2e/oauth_creds.json',
      'file:///C:/Users/Rinyi/.gemini:$DATA',
      'file:///\\\\?\\C:\\Users\\Rinyi\\.gemini.\\oauth_creds.json',
      'file:///home/dev/.gemini/settings.json',
      '~/.gemini/oauth_creds.json',
      '%USERPROFILE%\\.gemini\\oauth_creds.json',
      '.gemini/oauth_creds.json',
      './.gemini./settings.json',
      'nested/.GEMINI /token.json',
      'file:///C:/Users/Rinyi/Documents/agy-mobile/../.gemini/oauth_creds.json',
    ];

    for (const href of forbiddenInputs) {
      const res = resolveFileLink(href, {
        projects: [...WIN_PROJECTS, ...UNIX_PROJECTS],
        activeProjectId: 'proj_agy',
      });
      expect(res.kind, `expected blocked for ${href}`).toBe('blocked');
      if (res.kind === 'blocked') {
        expect(res.reason, `expected forbidden_gemini for ${href}`).toBe('forbidden_gemini');
      }
    }

    // Safe sibling names containing "gemini" must NOT be false-positived
    expect(hasForbiddenGeminiSegment('C:\\Users\\Rinyi\\dev\\gemini-app\\src\\index.ts')).toBe(false);
    expect(hasForbiddenGeminiSegment('C:\\Users\\Rinyi\\dev\\my.gemini\\index.ts')).toBe(false);
    expect(hasForbiddenGeminiSegment('C:\\Users\\Rinyi\\dev\\.gemini-notes\\index.ts')).toBe(false);

    const safeSibling = resolveFileLink('file:///C:/Users/Rinyi/dev/gemini-app/src/index.ts', {
      projects: WIN_PROJECTS,
    });
    expect(safeSibling.kind).toBe('resolved');
  });

  it('rejects .. traversal, encoded traversal, NUL bytes, ADS colons, and malformed percent-encoding fail-closed', () => {
    const traversalInputs = [
      '../secret.txt',
      './src/../../secret.txt',
      'src/../AGENTS.md',
      '%2e%2e/secret.txt',
      '.%2e/secret.txt',
      '%2e./secret.txt',
      '%2e%2e%20/secret.txt',
      'file:///C:/Users/Rinyi/Documents/agy-mobile/../other/secret.txt',
      'file:///C:/Users/Rinyi/Documents/agy-mobile/%2e%2e/other/secret.txt',
      'file:///home/dev/eval-harness/src/../../etc/passwd',
      'file://remotehost/share/../secret.txt',
    ];

    for (const href of traversalInputs) {
      const res = resolveFileLink(href, {
        projects: [...WIN_PROJECTS, ...UNIX_PROJECTS],
        activeProjectId: 'proj_agy',
      });
      expect(res.kind, `expected blocked for ${href}`).toBe('blocked');
      if (res.kind === 'blocked') {
        expect(res.reason, `expected path_traversal for ${href}`).toBe('path_traversal');
      }
    }

    // Malformed percent-encoding, NUL byte, ADS colon
    const invalidInputs = [
      'file:///C:/Users/Rinyi/Documents/agy-mobile/bad%ZZ.ts',
      'file:///C:/Users/Rinyi/Documents/agy-mobile/nul%00.ts',
      'file:///C:/Users/Rinyi/Documents/agy-mobile/foo.txt:hiddenstream',
      'file:relative.txt',
    ];
    for (const href of invalidInputs) {
      const res = resolveFileLink(href, {
        projects: WIN_PROJECTS,
        activeProjectId: 'proj_agy',
      });
      expect(res.kind, `expected blocked for ${href}`).toBe('blocked');
      if (res.kind === 'blocked') {
        expect(res.reason, `expected invalid_uri for ${href}`).toBe('invalid_uri');
      }
    }
  });
});
