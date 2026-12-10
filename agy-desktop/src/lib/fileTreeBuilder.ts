import type { GitDiffFile, GitStatusResponse } from '../types/models';

export type ChangeBucket = 'staged' | 'unstaged' | 'untracked';
export type FileChangeStatus = 'M' | 'A' | 'D' | 'R' | '?';

export interface ChangedFileInput {
  path: string;
  oldPath?: string | null;
  status: string;
  bucket?: ChangeBucket;
  additions?: number;
  deletions?: number;
}

export interface FileTreeDirNode {
  kind: 'dir';
  id: string;
  name: string;
  path: string;
  children: FileTreeNode[];
  fileCount: number;
  additions: number;
  deletions: number;
}

export interface FileTreeFileNode {
  kind: 'file';
  id: string;
  name: string;
  path: string;
  oldPath: string | null;
  status: FileChangeStatus;
  bucket: ChangeBucket;
  buckets: ChangeBucket[];
  additions: number;
  deletions: number;
}

export type FileTreeNode = FileTreeDirNode | FileTreeFileNode;

export interface BuildFileTreeOptions {
  /** Collapse chains of single-child directories (e.g. `src/components/modals`). Default `true`. */
  compress?: boolean;
  /** Keep separate leaf nodes when the same path appears in multiple buckets. Default `false`. */
  separateBuckets?: boolean;
}

const BUCKET_ORDER: Record<ChangeBucket, number> = {
  staged: 0,
  unstaged: 1,
  untracked: 2,
};

function normalizeRelPath(raw: string): string {
  return raw
    .replace(/\\/g, '/')
    .replace(/\/+/g, '/')
    .replace(/^(?:\.\/)+/, '')
    .replace(/^\/+|\/+$/g, '');
}

/**
 * Normalizes raw git porcelain or diff status markers into canonical UI badges.
 */
export function normalizeChangeStatus(status: string, bucket?: ChangeBucket): FileChangeStatus {
  const s = (status || '').trim().toUpperCase();
  if (bucket === 'untracked' || s === '?' || s === '??' || s === 'UNTRACKED') return '?';
  if (s.startsWith('A')) return 'A';
  if (s.startsWith('D')) return 'D';
  if (s.startsWith('R') || s.startsWith('C')) return 'R';
  return 'M';
}

interface MutableDir {
  name: string;
  path: string;
  dirs: Map<string, MutableDir>;
  files: Map<string, FileTreeFileNode>;
}

function createMutableDir(name: string, path: string): MutableDir {
  return { name, path, dirs: new Map(), files: new Map() };
}

function compareNames(a: string, b: string): number {
  return a.localeCompare(b, undefined, { sensitivity: 'base', numeric: true });
}

function finalizeDir(dir: MutableDir, compress: boolean): FileTreeDirNode {
  const dirChildren: FileTreeDirNode[] = [];
  for (const child of dir.dirs.values()) {
    dirChildren.push(finalizeDir(child, compress));
  }
  dirChildren.sort((a, b) => compareNames(a.name, b.name));

  const fileChildren = Array.from(dir.files.values()).sort((a, b) => {
    const byName = compareNames(a.name, b.name);
    return byName !== 0 ? byName : BUCKET_ORDER[a.bucket] - BUCKET_ORDER[b.bucket];
  });

  const children: FileTreeNode[] = [...dirChildren, ...fileChildren];
  let fileCount = 0;
  let additions = 0;
  let deletions = 0;
  for (const child of children) {
    if (child.kind === 'dir') {
      fileCount += child.fileCount;
      additions += child.additions;
      deletions += child.deletions;
    } else {
      fileCount += 1;
      additions += child.additions;
      deletions += child.deletions;
    }
  }

  let node: FileTreeDirNode = {
    kind: 'dir',
    id: `dir:${dir.path}`,
    name: dir.name,
    path: dir.path,
    children,
    fileCount,
    additions,
    deletions,
  };

  if (compress) {
    while (node.children.length === 1 && node.children[0].kind === 'dir') {
      const only = node.children[0];
      node = {
        kind: 'dir',
        id: only.id,
        name: `${node.name}/${only.name}`,
        path: only.path,
        children: only.children,
        fileCount: only.fileCount,
        additions: only.additions,
        deletions: only.deletions,
      };
    }
  }

  return node;
}

/**
 * Builds a deterministic, sorted tree hierarchy of changed repository files with
 * optional single-child directory path compression (`src/components/modals`).
 */
export function buildChangedFileTree(
  entries: readonly ChangedFileInput[],
  options: BuildFileTreeOptions = {}
): FileTreeNode[] {
  const compress = options.compress ?? true;
  const separateBuckets = options.separateBuckets ?? false;
  const root = createMutableDir('', '');

  for (const entry of entries) {
    const normPath = normalizeRelPath(entry.path);
    if (!normPath) continue;
    const segments = normPath.split('/').filter(Boolean);
    if (segments.length === 0) continue;

    const bucket: ChangeBucket =
      entry.bucket ?? (normalizeChangeStatus(entry.status) === '?' ? 'untracked' : 'unstaged');
    const status = normalizeChangeStatus(entry.status, bucket);
    const additions = Math.max(0, entry.additions ?? 0);
    const deletions = Math.max(0, entry.deletions ?? 0);

    let cursor = root;
    for (let i = 0; i < segments.length - 1; i += 1) {
      const seg = segments[i];
      const nextPath = cursor.path ? `${cursor.path}/${seg}` : seg;
      let nextDir = cursor.dirs.get(seg);
      if (!nextDir) {
        nextDir = createMutableDir(seg, nextPath);
        cursor.dirs.set(seg, nextDir);
      }
      cursor = nextDir;
    }

    const fileName = segments[segments.length - 1];
    const key = separateBuckets ? `${bucket}:${fileName}` : fileName;
    const existing = cursor.files.get(key);
    if (!existing) {
      cursor.files.set(key, {
        kind: 'file',
        id: separateBuckets ? `file:${bucket}:${normPath}` : `file:${normPath}`,
        name: fileName,
        path: normPath,
        oldPath: entry.oldPath ? normalizeRelPath(entry.oldPath) : null,
        status,
        bucket,
        buckets: [bucket],
        additions,
        deletions,
      });
    } else {
      const buckets = existing.buckets.includes(bucket)
        ? existing.buckets
        : [...existing.buckets, bucket].sort((a, b) => BUCKET_ORDER[a] - BUCKET_ORDER[b]);
      const primaryBucket = buckets[0];
      cursor.files.set(key, {
        ...existing,
        bucket: primaryBucket,
        buckets,
        status: existing.bucket === primaryBucket ? existing.status : status,
        oldPath: existing.oldPath ?? (entry.oldPath ? normalizeRelPath(entry.oldPath) : null),
        additions: existing.additions + additions,
        deletions: existing.deletions + deletions,
      });
    }
  }

  const topDirs = Array.from(root.dirs.values())
    .map((child) => finalizeDir(child, compress))
    .sort((a, b) => compareNames(a.name, b.name));
  const topFiles = Array.from(root.files.values()).sort((a, b) => {
    const byName = compareNames(a.name, b.name);
    return byName !== 0 ? byName : BUCKET_ORDER[a.bucket] - BUCKET_ORDER[b.bucket];
  });
  return [...topDirs, ...topFiles];
}

/**
 * Splits a `GitStatusResponse` into compressed trees for `staged`, `unstaged`, and `untracked`.
 */
export function groupGitStatusByBucket(
  status: GitStatusResponse | null,
  options?: Pick<BuildFileTreeOptions, 'compress'>
): Record<ChangeBucket, FileTreeNode[]> {
  if (!status) {
    return { staged: [], unstaged: [], untracked: [] };
  }
  const mapEntries = (
    list: GitStatusResponse['staged'],
    bucket: ChangeBucket
  ): ChangedFileInput[] =>
    list.map((entry) => ({
      path: entry.path,
      status: entry.status,
      bucket,
      additions: entry.additions,
      deletions: entry.deletions,
    }));

  return {
    staged: buildChangedFileTree(mapEntries(status.staged, 'staged'), options),
    unstaged: buildChangedFileTree(mapEntries(status.unstaged, 'unstaged'), options),
    untracked: buildChangedFileTree(mapEntries(status.untracked, 'untracked'), options),
  };
}

/**
 * Converts parsed unified diff file cards into a compressed file tree.
 */
export function buildDiffFilesTree(
  files: readonly GitDiffFile[],
  opts: { staged: boolean; untrackedPaths?: ReadonlySet<string>; compress?: boolean }
): FileTreeNode[] {
  const inputs: ChangedFileInput[] = files.map((file) => {
    const isUntracked =
      !opts.staged &&
      (opts.untrackedPaths?.has(file.path) || normalizeChangeStatus(file.status) === '?');
    const bucket: ChangeBucket = opts.staged ? 'staged' : isUntracked ? 'untracked' : 'unstaged';
    return {
      path: file.path,
      oldPath: file.oldPath,
      status: isUntracked ? '?' : file.status,
      bucket,
      additions: file.additions,
      deletions: file.deletions,
    };
  });
  return buildChangedFileTree(inputs, { compress: opts.compress ?? true });
}

/**
 * Collects every directory node path from a tree for bulk expand/collapse controls.
 */
export function collectDirPaths(nodes: readonly FileTreeNode[]): string[] {
  const out: string[] = [];
  const visit = (list: readonly FileTreeNode[]) => {
    for (const node of list) {
      if (node.kind === 'dir') {
        out.push(node.path);
        visit(node.children);
      }
    }
  };
  visit(nodes);
  return out;
}
