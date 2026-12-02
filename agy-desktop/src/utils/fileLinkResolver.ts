import type { ProjectSummary } from '../types/models';

export interface FileLineRange {
  startLine: number;
  endLine: number;
}

export type LinkClassification =
  | { kind: 'external'; href: string; externalTargetBlank: boolean }
  | { kind: 'anchor'; href: string }
  | { kind: 'unsafe'; href: string; reason: string }
  | { kind: 'file'; href: string };

export type FileLinkResolution =
  | {
      kind: 'resolved';
      projectId: string;
      projectName: string;
      relativePath: string;
      lineRange: FileLineRange | null;
      rawHref: string;
    }
  | {
      kind: 'blocked';
      reason: 'forbidden_gemini' | 'path_traversal' | 'invalid_uri';
      message: string;
      rawHref: string;
    }
  | {
      kind: 'outside_workspace';
      reason: 'not_in_registered_projects' | 'no_active_project' | 'directory_path';
      targetPath: string;
      message: string;
      rawHref: string;
    };

export interface ResolveFileLinkContext {
  projects: readonly ProjectSummary[];
  activeProjectId?: string | null;
}

const SAFE_EXTERNAL_PROTOCOL = /^(https?|ircs?|mailto|xmpp)$/i;
const WINDOWS_DRIVE_PREFIX = /^[a-zA-Z]:[/\\]/;
const SCHEME_PREFIX = /^([a-zA-Z][a-zA-Z0-9+.-]*):/;
const CONTROL_CHARS = /[\u0000-\u001f\u007f]/;

/**
 * Safe custom `urlTransform` for `react-markdown` v10.
 *
 * `react-markdown`'s `defaultUrlTransform` strips `file://` and Windows drive paths
 * to `""`. We allow `file:` and `C:/...` ONLY on `<a href>` so our custom `<a>`
 * component can intercept clicks and open authorized workspace files inside the
 * RightPane inspector. Images and other elements never receive `file:` URLs, and
 * dangerous schemes (`javascript:`, `data:`, `vbscript:`, etc.) remain stripped.
 */
export function markdownUrlTransform(
  url: string,
  key: string,
  node?: { tagName?: string }
): string {
  const trimmed = (url ?? '').trim();
  if (!trimmed || CONTROL_CHARS.test(trimmed)) {
    return '';
  }

  const isAnchorHref = key === 'href' && node?.tagName === 'a';

  if (WINDOWS_DRIVE_PREFIX.test(trimmed)) {
    return isAnchorHref ? trimmed : '';
  }

  const schemeMatch = SCHEME_PREFIX.exec(trimmed);
  if (!schemeMatch) {
    // Allow Windows verbatim path ONLY on `<a href>` (still intercepted, never navigated).
    if (trimmed.startsWith('\\\\?\\') || trimmed.startsWith('//?/')) {
      return isAnchorHref ? trimmed : '';
    }
    // Reject protocol-relative URLs like `//evil.example/x`
    if (trimmed.startsWith('//')) {
      return '';
    }
    return trimmed;
  }

  const scheme = schemeMatch[1].toLowerCase();
  if (scheme === 'file') {
    return isAnchorHref ? trimmed : '';
  }
  if (SAFE_EXTERNAL_PROTOCOL.test(scheme)) {
    return trimmed;
  }

  return '';
}

/**
 * Classifies a Markdown link href into external web/mailto, in-document anchor,
 * unsafe/blocked scheme, or local/workspace file link.
 */
export function classifyMarkdownHref(rawHref: string | undefined | null): LinkClassification {
  const trimmed = (rawHref ?? '').trim();
  if (!trimmed) {
    return { kind: 'unsafe', href: '', reason: 'Empty link' };
  }
  if (CONTROL_CHARS.test(trimmed)) {
    return { kind: 'unsafe', href: trimmed, reason: 'Blocked control characters in link' };
  }
  if (trimmed.startsWith('#')) {
    return { kind: 'anchor', href: trimmed };
  }
  if (WINDOWS_DRIVE_PREFIX.test(trimmed)) {
    return { kind: 'file', href: trimmed };
  }
  if (trimmed.startsWith('\\\\?\\') || trimmed.startsWith('//?/')) {
    return { kind: 'file', href: trimmed };
  }

  const schemeMatch = SCHEME_PREFIX.exec(trimmed);
  if (schemeMatch) {
    const scheme = schemeMatch[1].toLowerCase();
    if (scheme === 'file') {
      return { kind: 'file', href: trimmed };
    }
    if (SAFE_EXTERNAL_PROTOCOL.test(scheme)) {
      return {
        kind: 'external',
        href: trimmed,
        externalTargetBlank: scheme === 'http' || scheme === 'https',
      };
    }
    return {
      kind: 'unsafe',
      href: trimmed,
      reason: `Unsupported URL scheme "${scheme}:" is blocked`,
    };
  }

  if (trimmed.startsWith('//')) {
    return {
      kind: 'unsafe',
      href: trimmed,
      reason: 'Protocol-relative links are not supported',
    };
  }

  return { kind: 'file', href: trimmed };
}

/**
 * Parses line anchors such as `#L10`, `#L10-L20`, `#L10-20`, `#l10C4-l20C12`.
 * Always normalizes `startLine <= endLine` and rejects non-positive line numbers.
 */
export function parseLineRangeAnchor(fragment: string): FileLineRange | null {
  const cleaned = fragment.trim().replace(/^#/, '');
  if (!cleaned) return null;
  const m = /^L(\d+)(?:C\d+)?(?:-L?(\d+)(?:C\d+)?)?$/i.exec(cleaned);
  if (!m) return null;
  const a = Number(m[1]);
  const b = m[2] !== undefined ? Number(m[2]) : a;
  if (!Number.isSafeInteger(a) || !Number.isSafeInteger(b) || a < 1 || b < 1) {
    return null;
  }
  return {
    startLine: Math.min(a, b),
    endLine: Math.max(a, b),
  };
}

/**
 * Strict Google Antigravity ToS guard (Windows & POSIX):
 * Rejects any path containing a `.gemini` segment, case-insensitively,
 * including Windows NTFS trailing-dot / trailing-space normalization variants
 * (e.g., `.gemini.`, `.gemini...`, `.gemini `, `.GEMINI. .`) and ADS syntax.
 */
export function hasForbiddenGeminiSegment(rawPath: string): boolean {
  const normalized = stripVerbatimPrefix(rawPath.replace(/\\/g, '/'));
  const segments = normalized.split('/');
  for (const seg of segments) {
    if (!seg) continue;
    const trimmed = seg.trim();
    const base = trimmed.replace(/[. ]+$/, '').toLowerCase();
    if (base === '.gemini' || base.startsWith('.gemini:')) {
      return true;
    }
    const colonIdx = trimmed.indexOf(':');
    if (colonIdx > 0) {
      const beforeColon = trimmed.slice(0, colonIdx).replace(/[. ]+$/, '').toLowerCase();
      if (beforeColon === '.gemini') {
        return true;
      }
    }
  }
  return false;
}

function stripVerbatimPrefix(slashPath: string): string {
  if (slashPath.startsWith('///?/UNC/') || slashPath.startsWith('///?/unc/')) {
    return `//${slashPath.slice('///?/UNC/'.length)}`;
  }
  if (slashPath.startsWith('//?/UNC/') || slashPath.startsWith('//?/unc/')) {
    return `//${slashPath.slice('//?/UNC/'.length)}`;
  }
  if (slashPath.startsWith('///?/')) {
    return slashPath.slice('///?/'.length);
  }
  if (slashPath.startsWith('//?/')) {
    return slashPath.slice('//?/'.length);
  }
  if (slashPath.startsWith('/?/')) {
    return slashPath.slice('/?/'.length);
  }
  return slashPath;
}

function detectUnsafeSegments(
  rawPath: string,
  allowLeadingWindowsDrive: boolean
): 'path_traversal' | 'invalid_uri' | null {
  if (CONTROL_CHARS.test(rawPath)) {
    return 'invalid_uri';
  }
  const normalized = stripVerbatimPrefix(rawPath.replace(/\\/g, '/'));
  const segments = normalized.split('/');
  let sawFirstNonEmpty = false;
  for (const seg of segments) {
    if (!seg) continue;
    const trimmed = seg.trim();
    if (seg === '..' || trimmed === '..') {
      return 'path_traversal';
    }
    if (!sawFirstNonEmpty) {
      sawFirstNonEmpty = true;
      if (allowLeadingWindowsDrive && /^[a-zA-Z]:$/.test(seg)) {
        continue;
      }
    }
    if (seg.includes(':')) {
      return 'invalid_uri';
    }
  }
  return null;
}

interface ParsedAbsolutePath {
  os: 'windows' | 'unix';
  drive: string; // lowercase single letter for windows, '' for unix
  segments: string[];
}

function parseNormalizedAbsolutePath(rawPath: string): ParsedAbsolutePath | null {
  const slash = stripVerbatimPrefix(rawPath.replace(/\\/g, '/'));
  const winMatch = /^([a-zA-Z]):(?:\/(.*))?$/.exec(slash);
  if (winMatch) {
    const drive = winMatch[1].toLowerCase();
    const rest = winMatch[2] ?? '';
    const segments = rest.split('/').filter((s) => s !== '' && s !== '.');
    return { os: 'windows', drive, segments };
  }
  if (slash.startsWith('/') && !slash.startsWith('//')) {
    const segments = slash.split('/').filter((s) => s !== '' && s !== '.');
    return { os: 'unix', drive: '', segments };
  }
  return null;
}

function safeDecodeUriComponent(raw: string): string | null {
  try {
    return decodeURIComponent(raw);
  } catch {
    return null;
  }
}

function splitFragment(rawHref: string): { beforeHash: string; fragment: string } {
  const hashIdx = rawHref.indexOf('#');
  if (hashIdx < 0) {
    return { beforeHash: rawHref, fragment: '' };
  }
  return {
    beforeHash: rawHref.slice(0, hashIdx),
    fragment: rawHref.slice(hashIdx + 1),
  };
}

/**
 * Strips query string `?foo=bar` while preserving Windows verbatim `\\?\` or `//?/` prefixes.
 */
function stripQueryPreservingVerbatim(pathPart: string): string {
  const slash = pathPart.replace(/\\/g, '/');
  let searchFrom = 0;
  if (slash.startsWith('file:///') && slash.slice('file:///'.length).startsWith('//?/')) {
    searchFrom = 'file://///?/'.length;
  } else if (slash.startsWith('file:///') && slash.slice('file:///'.length).startsWith('/?/')) {
    searchFrom = 'file:////?/'.length;
  } else if (slash.startsWith('//?/')) {
    searchFrom = '//?/'.length;
  }
  const qIdx = pathPart.indexOf('?', searchFrom);
  return qIdx >= 0 ? pathPart.slice(0, qIdx) : pathPart;
}

interface ExtractedFileUri {
  ok: true;
  rawPath: string;
  decodedPath: string;
}

type ExtractedFileUriError =
  | {
      ok: false;
      kind: 'blocked';
      reason: 'invalid_uri';
      message: string;
      targetPath: string;
    }
  | {
      ok: false;
      kind: 'outside_workspace';
      reason: 'not_in_registered_projects';
      message: string;
      targetPath: string;
    };

function extractLocalPathFromFileUri(uriWithoutQueryAndHash: string): ExtractedFileUri | ExtractedFileUriError {
  const afterScheme = uriWithoutQueryAndHash.slice('file:'.length);
  if (!afterScheme) {
    return {
      ok: false,
      kind: 'blocked',
      reason: 'invalid_uri',
      message: 'Malformed file:// URI with empty path.',
      targetPath: uriWithoutQueryAndHash,
    };
  }

  let rawPath = '';
  if (afterScheme.startsWith('///')) {
    // Standard local file URI: `file:///C:/...` or `file:///home/...`
    rawPath = afterScheme.slice(2);
  } else if (/^\/\/(localhost|127\.0\.0\.1)\//i.test(afterScheme)) {
    // RFC 8089 localhost authority: `file://localhost/C:/...` or `file://localhost/home/...`
    rawPath = afterScheme.replace(/^\/\/(localhost|127\.0\.0\.1)/i, '');
  } else if (/^\/\/[a-zA-Z](?::|%3[aA])[/\\]/.test(afterScheme)) {
    // Common 2-slash Windows variant: `file://C:/Users/...`
    rawPath = afterScheme.slice(2);
  } else if (afterScheme.startsWith('//')) {
    // Non-local remote host / UNC authority (e.g., `file://remotehost/share/file`)
    const decoded = safeDecodeUriComponent(afterScheme) ?? afterScheme;
    return {
      ok: false,
      kind: 'outside_workspace',
      reason: 'not_in_registered_projects',
      message: 'Remote host file:// URIs are outside authorized workspaces.',
      targetPath: decoded,
    };
  } else if (afterScheme.startsWith('/')) {
    // Single-slash RFC 8089 local file URI: `file:/C:/...` or `file:/home/...`
    rawPath = afterScheme;
  } else {
    return {
      ok: false,
      kind: 'blocked',
      reason: 'invalid_uri',
      message: 'Malformed file:// URI.',
      targetPath: uriWithoutQueryAndHash,
    };
  }

  const decoded = safeDecodeUriComponent(rawPath);
  if (decoded === null) {
    return {
      ok: false,
      kind: 'blocked',
      reason: 'invalid_uri',
      message: 'Malformed percent-encoding in file:// URI.',
      targetPath: rawPath,
    };
  }

  let normalizedPath = decoded.replace(/\\/g, '/');
  // Strip Windows verbatim prefix embedded after leading slash (e.g. `/\\?\C:/...` or `//?/C:/...`)
  if (normalizedPath.startsWith('///?/')) {
    normalizedPath = normalizedPath.slice('///?/'.length);
  } else if (normalizedPath.startsWith('//?/')) {
    normalizedPath = normalizedPath.slice('//?/'.length);
  } else if (normalizedPath.startsWith('/?/')) {
    normalizedPath = normalizedPath.slice('/?/'.length);
  }
  // Convert `/C:/...` -> `C:/...`
  if (/^\/[a-zA-Z]:(?:\/|$)/.test(normalizedPath)) {
    normalizedPath = normalizedPath.slice(1);
  }

  return {
    ok: true,
    rawPath,
    decodedPath: normalizedPath,
  };
}

function matchAbsolutePathToProject(
  target: ParsedAbsolutePath,
  projects: readonly ProjectSummary[],
  activeProjectId?: string | null
): { project: ProjectSummary; relativePath: string } | null {
  let bestProject: ProjectSummary | null = null;
  let bestDepth = -1;
  let bestRelSegments: string[] = [];

  for (const project of projects) {
    if (!project.path || hasForbiddenGeminiSegment(project.path)) {
      continue;
    }
    const root = parseNormalizedAbsolutePath(project.path);
    if (!root || root.os !== target.os) {
      continue;
    }
    if (root.os === 'windows' && root.drive !== target.drive) {
      continue;
    }
    if (target.segments.length < root.segments.length) {
      continue;
    }

    let matched = true;
    for (let i = 0; i < root.segments.length; i++) {
      const a = target.segments[i];
      const b = root.segments[i];
      if (root.os === 'windows') {
        if (a.toLowerCase() !== b.toLowerCase()) {
          matched = false;
          break;
        }
      } else if (a !== b) {
        matched = false;
        break;
      }
    }
    if (!matched) continue;

    const depth = root.segments.length;
    const isBetter =
      depth > bestDepth ||
      (depth === bestDepth && activeProjectId && project.id === activeProjectId);
    if (isBetter) {
      bestProject = project;
      bestDepth = depth;
      bestRelSegments = target.segments.slice(root.segments.length);
    }
  }

  if (!bestProject) return null;
  return {
    project: bestProject,
    relativePath: bestRelSegments.join('/'),
  };
}

/**
 * Finds the registered project whose root exactly matches (or contains) a session `cwd`.
 */
export function findProjectIdForCwd(
  cwd: string | undefined | null,
  projects: readonly ProjectSummary[]
): string | null {
  const trimmed = (cwd ?? '').trim();
  if (!trimmed || hasForbiddenGeminiSegment(trimmed)) return null;
  const parsed = parseNormalizedAbsolutePath(trimmed);
  if (!parsed) return null;
  const match = matchAbsolutePathToProject(parsed, projects, null);
  return match ? match.project.id : null;
}

/**
 * Resolves a Markdown file link (`file:///C:/...`, `file:///home/...`, bare absolute
 * path, or workspace-relative path, with optional `#L10` / `#L10-L20` line anchor)
 * strictly against the active server's registered projects.
 *
 * Security & Google Antigravity ToS guarantees:
 * - Fail-closed rejection of any `.gemini` segment (case-insensitive, including
 *   Windows NTFS trailing dot/space variants like `.gemini.`).
 * - Fail-closed rejection of any `..` path traversal, NUL bytes, malformed `%`
 *   sequences, or invalid Windows ADS colons.
 * - Longest-prefix matching with strict segment-boundary checks (never matches
 *   sibling directories like `agy-mobile-evil` against `agy-mobile`).
 */
export function resolveFileLink(
  rawHref: string,
  context: ResolveFileLinkContext
): FileLinkResolution {
  const trimmed = (rawHref ?? '').trim();
  if (!trimmed || CONTROL_CHARS.test(trimmed)) {
    return {
      kind: 'blocked',
      reason: 'invalid_uri',
      message: 'File link is empty or contains invalid characters.',
      rawHref,
    };
  }

  const { beforeHash, fragment } = splitFragment(trimmed);
  const lineRange = parseLineRangeAnchor(fragment);
  const withoutQuery = stripQueryPreservingVerbatim(beforeHash);

  const isFileUri = /^file:/i.test(withoutQuery);

  let rawPathForChecks = withoutQuery;
  let decodedPath = '';
  let isAbsolute = false;

  if (isFileUri) {
    // Check raw URI before decoding too (defense in depth)
    if (hasForbiddenGeminiSegment(withoutQuery)) {
      return {
        kind: 'blocked',
        reason: 'forbidden_gemini',
        message: 'Access to .gemini directories is strictly prohibited for Google Antigravity ToS compliance.',
        rawHref,
      };
    }
    const extracted = extractLocalPathFromFileUri(withoutQuery);
    if (!extracted.ok) {
      if (extracted.kind === 'blocked') {
        return {
          kind: 'blocked',
          reason: 'invalid_uri',
          message: extracted.message,
          rawHref,
        };
      }
      // Still check `.gemini` / `..` on remote host path fail-closed before outside_workspace
      if (hasForbiddenGeminiSegment(extracted.targetPath)) {
        return {
          kind: 'blocked',
          reason: 'forbidden_gemini',
          message: 'Access to .gemini directories is strictly prohibited for Google Antigravity ToS compliance.',
          rawHref,
        };
      }
      if (detectUnsafeSegments(extracted.targetPath, false) === 'path_traversal') {
        return {
          kind: 'blocked',
          reason: 'path_traversal',
          message: 'Relative parent traversal ("..") is blocked for workspace security.',
          rawHref,
        };
      }
      return {
        kind: 'outside_workspace',
        reason: extracted.reason,
        targetPath: extracted.targetPath,
        message: extracted.message,
        rawHref,
      };
    }
    rawPathForChecks = extracted.rawPath;
    decodedPath = extracted.decodedPath;
    isAbsolute = true;
  } else {
    // Check raw path before URI decoding too so `%USERPROFILE%\.gemini\...` is caught as forbidden_gemini
    if (hasForbiddenGeminiSegment(withoutQuery)) {
      return {
        kind: 'blocked',
        reason: 'forbidden_gemini',
        message: 'Access to .gemini directories is strictly prohibited for Google Antigravity ToS compliance.',
        rawHref,
      };
    }
    const rawSlash = withoutQuery.replace(/\\/g, '/');
    if (/^%userprofile%(?:\/|$)/i.test(rawSlash)) {
      if (detectUnsafeSegments(withoutQuery, false) === 'path_traversal') {
        return {
          kind: 'blocked',
          reason: 'path_traversal',
          message: 'Relative parent traversal ("..") is blocked for workspace security.',
          rawHref,
        };
      }
      return {
        kind: 'outside_workspace',
        reason: 'not_in_registered_projects',
        targetPath: withoutQuery,
        message: `Path "${withoutQuery}" is outside authorized workspaces.`,
        rawHref,
      };
    }
    const decoded = safeDecodeUriComponent(withoutQuery);
    if (decoded === null) {
      return {
        kind: 'blocked',
        reason: 'invalid_uri',
        message: 'Malformed percent-encoding in file link.',
        rawHref,
      };
    }
    rawPathForChecks = withoutQuery;
    decodedPath = decoded;
  }

  // 1. MANDATORY ToS Gate: reject `.gemini` (raw + decoded, incl. `.gemini.` NTFS variants)
  if (hasForbiddenGeminiSegment(rawPathForChecks) || hasForbiddenGeminiSegment(decodedPath)) {
    return {
      kind: 'blocked',
      reason: 'forbidden_gemini',
      message: 'Access to .gemini directories is strictly prohibited for Google Antigravity ToS compliance.',
      rawHref,
    };
  }

  const slashDecoded = stripVerbatimPrefix(decodedPath.replace(/\\/g, '/'));
  const looksHomeRelative =
    slashDecoded === '~' ||
    slashDecoded.startsWith('~/') ||
    /^%userprofile%(?:\/|$)/i.test(slashDecoded);
  const looksAbsolute =
    isAbsolute ||
    /^[a-zA-Z]:(?:\/|$)/.test(slashDecoded) ||
    slashDecoded.startsWith('/');

  // 2. Reject `..` traversal, NUL bytes, and invalid colons fail-closed (raw + decoded)
  const rawUnsafe = detectUnsafeSegments(rawPathForChecks, looksAbsolute);
  const decodedUnsafe = detectUnsafeSegments(decodedPath, looksAbsolute);
  const unsafe = rawUnsafe ?? decodedUnsafe;
  if (unsafe === 'path_traversal') {
    return {
      kind: 'blocked',
      reason: 'path_traversal',
      message: 'Relative parent traversal ("..") is blocked for workspace security.',
      rawHref,
    };
  }
  if (unsafe === 'invalid_uri') {
    return {
      kind: 'blocked',
      reason: 'invalid_uri',
      message: 'Invalid or unsupported characters in file path.',
      rawHref,
    };
  }

  // Home-relative paths (`~/...`, `%USERPROFILE%/...`) cannot be treated as workspace-relative
  if (looksHomeRelative) {
    return {
      kind: 'outside_workspace',
      reason: 'not_in_registered_projects',
      targetPath: decodedPath,
      message: `Path "${decodedPath}" is outside authorized workspaces.`,
      rawHref,
    };
  }

  // 3. Absolute path resolution against active server's registered projects
  if (looksAbsolute) {
    const parsedAbs = parseNormalizedAbsolutePath(decodedPath);
    if (!parsedAbs) {
      return {
        kind: 'outside_workspace',
        reason: 'not_in_registered_projects',
        targetPath: decodedPath,
        message: `Path "${decodedPath}" is outside authorized workspaces.`,
        rawHref,
      };
    }

    const match = matchAbsolutePathToProject(parsedAbs, context.projects, context.activeProjectId);
    if (!match) {
      return {
        kind: 'outside_workspace',
        reason: 'not_in_registered_projects',
        targetPath: decodedPath,
        message: `"${decodedPath}" is outside registered workspaces on this server.`,
        rawHref,
      };
    }

    if (!match.relativePath) {
      return {
        kind: 'outside_workspace',
        reason: 'directory_path',
        targetPath: decodedPath,
        message: `"${match.project.name}" is a workspace root directory, not a file.`,
        rawHref,
      };
    }

    return {
      kind: 'resolved',
      projectId: match.project.id,
      projectName: match.project.name,
      relativePath: match.relativePath,
      lineRange,
      rawHref,
    };
  }

  // 4. Workspace-relative file path resolution against active session / draft project
  const relSegments = slashDecoded.split('/').filter((s) => s !== '' && s !== '.');
  if (relSegments.length === 0) {
    return {
      kind: 'outside_workspace',
      reason: 'directory_path',
      targetPath: decodedPath,
      message: 'Link points to a directory rather than a file.',
      rawHref,
    };
  }

  const activeProject = context.activeProjectId
    ? context.projects.find((p) => p.id === context.activeProjectId) ?? null
    : null;

  if (!activeProject) {
    return {
      kind: 'outside_workspace',
      reason: 'no_active_project',
      targetPath: relSegments.join('/'),
      message: `Select a workspace to open relative file link "${relSegments.join('/')}".`,
      rawHref,
    };
  }

  if (hasForbiddenGeminiSegment(activeProject.path)) {
    return {
      kind: 'blocked',
      reason: 'forbidden_gemini',
      message: 'Access to .gemini directories is strictly prohibited for Google Antigravity ToS compliance.',
      rawHref,
    };
  }

  return {
    kind: 'resolved',
    projectId: activeProject.id,
    projectName: activeProject.name,
    relativePath: relSegments.join('/'),
    lineRange,
    rawHref,
  };
}
