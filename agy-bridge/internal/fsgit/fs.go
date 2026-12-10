package fsgit

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"
	"unicode/utf8"
)

// DefaultMaxFileBytes is the default 1 MiB read limit for ReadFile.
const DefaultMaxFileBytes int64 = 1 << 20

const (
	DefaultFileIndexTimeout = 10 * time.Second
	DefaultFileIndexLimit   = 500
	MaxFileIndexLimit       = 2000
	MaxFileIndexVisited     = 20000
)

const maxSymlinkHops = 40

// Typed sentinel errors for filesystem and Git boundary enforcement.
var (
	ErrPathOutOfBounds = errors.New("path is outside the allowed project root")
	ErrBinaryFile      = errors.New("binary file cannot be previewed as text")
	ErrFileTooLarge    = errors.New("file exceeds maximum allowed size")
	ErrNotDirectory    = errors.New("path is not a directory")
	ErrIsDirectory     = errors.New("path is a directory, not a regular file")
	ErrNotGitRepo      = errors.New("project root is not a git repository")
	ErrInvalidRevision = errors.New("invalid git commit hash")
	ErrCommitNotFound  = errors.New("git commit not found")
	ErrInvalidPath     = errors.New("invalid git path selection")
	ErrWorktreeDirty   = errors.New("worktree has uncommitted changes")
	ErrWorktreeLocked  = errors.New("worktree is locked")
	ErrWorktreeNotFound = errors.New("worktree not found")
	ErrWorktreeExists  = errors.New("worktree already exists")
	ErrInvalidWorktree = errors.New("invalid worktree path or name")
	ErrGitConflict     = errors.New("git operation conflict")
	ErrNothingToCommit = errors.New("nothing staged to commit")
)

type IndexedFile struct {
	Path  string `json:"path"`
	Name  string `json:"name"`
	Dir   string `json:"dir"`
	IsDir bool   `json:"is_dir,omitempty"`
}

type FileIndexResult struct {
	Files     []IndexedFile `json:"files"`
	Total     int           `json:"total"`
	Truncated bool          `json:"truncated"`
}

// TreeEntry represents a single file or directory entry returned by ListTree.
type TreeEntry struct {
	Name    string    `json:"name"`
	Path    string    `json:"path"`
	IsDir   bool      `json:"is_dir"`
	Size    int64     `json:"size"`
	ModTime time.Time `json:"mod_time"`
}

// FileContent represents a read-only UTF-8 text file returned by ReadFile.
type FileContent struct {
	Path     string    `json:"path"`
	Name     string    `json:"name"`
	Size     int64     `json:"size"`
	Content  string    `json:"content"`
	ModTime  time.Time `json:"mod_time"`
	MimeType string    `json:"mime_type,omitempty"`
}

// resolveRealRoot cleans and resolves symlinks on projectRoot, verifying it exists and is a directory.
func resolveRealRoot(projectRoot string) (string, error) {
	trimmed := strings.TrimSpace(projectRoot)
	if trimmed == "" || strings.ContainsRune(trimmed, 0) {
		return "", fmt.Errorf("%w: empty project root", ErrPathOutOfBounds)
	}
	absRoot, err := filepath.Abs(filepath.Clean(trimmed))
	if err != nil {
		return "", fmt.Errorf("%w: %v", ErrPathOutOfBounds, err)
	}
	realRoot, err := filepath.EvalSymlinks(absRoot)
	if err != nil {
		return "", fmt.Errorf("resolve project root: %w", err)
	}
	info, err := os.Stat(realRoot)
	if err != nil {
		return "", fmt.Errorf("stat project root: %w", err)
	}
	if !info.IsDir() {
		return "", fmt.Errorf("%w: %s", ErrNotDirectory, realRoot)
	}
	return filepath.Clean(realRoot), nil
}

// SafeResolvePath resolves relPath strictly within the symlink-resolved projectRoot.
// It rejects:
//   - NUL bytes
//   - absolute paths (leading '/')
//   - '..' traversal escaping projectRoot
//   - any symlink (including nested or dangling symlinks) pointing outside resolved projectRoot
//
// Non-existent leaf paths whose existing ancestors stay strictly inside projectRoot are
// permitted so callers (such as GitDiff on a deleted file) can validate them safely.
func SafeResolvePath(projectRoot, relPath string) (string, error) {
	realRoot, err := resolveRealRoot(projectRoot)
	if err != nil {
		return "", err
	}
	hops := 0
	return safeResolvePath(realRoot, relPath, &hops)
}

func safeResolvePath(realRoot, relPath string, hops *int) (string, error) {
	if strings.ContainsRune(relPath, 0) {
		return "", fmt.Errorf("%w: path contains NUL byte", ErrPathOutOfBounds)
	}
	if hasCredentialSegment(relPath) {
		return "", fmt.Errorf("%w: credential directory is forbidden", ErrPathOutOfBounds)
	}

	trimmed := strings.TrimSpace(relPath)
	if trimmed == "" || trimmed == "." {
		return realRoot, nil
	}

	// Reject any absolute, UNC, or Windows drive-letter / drive-relative path outright
	// (e.g., /etc/passwd, \Windows, \\server\share, //server/share, C:\foo, C:foo).
	if filepath.IsAbs(trimmed) ||
		strings.HasPrefix(trimmed, "/") ||
		strings.HasPrefix(trimmed, `\`) ||
		filepath.VolumeName(trimmed) != "" ||
		hasWindowsDrivePrefix(trimmed) {
		return "", fmt.Errorf("%w: absolute, UNC, or drive-prefixed path %q is forbidden", ErrPathOutOfBounds, relPath)
	}

	// Walk segments one-by-one WITHOUT pre-cleaning '..' so a symlink-to-outside followed
	// by '..' cannot bypass containment checks.
	rawSegs := strings.Split(strings.ReplaceAll(trimmed, `\`, "/"), "/")
	cur := realRoot

	for _, seg := range rawSegs {
		if seg == "" || seg == "." {
			continue
		}
		if runtime.GOOS == "windows" && strings.ContainsRune(seg, ':') {
			return "", fmt.Errorf("%w: invalid Windows path segment %q", ErrPathOutOfBounds, seg)
		}
		if seg == ".." {
			if fsPathsEqual(cur, realRoot) {
				return "", fmt.Errorf("%w: path traversal %q", ErrPathOutOfBounds, relPath)
			}
			cur = filepath.Dir(cur)
			if !isWithinRoot(realRoot, cur) {
				return "", fmt.Errorf("%w: path traversal %q", ErrPathOutOfBounds, relPath)
			}
			continue
		}

		next := filepath.Join(cur, seg)
		fi, err := os.Lstat(next)
		if err != nil {
			if os.IsNotExist(err) {
				// Non-existent component: stay purely lexical under cur (which is already verified inside realRoot).
				cur = next
				continue
			}
			return "", err
		}

		if isLinkOrJunction(fi.Mode()) {
			(*hops)++
			if *hops > maxSymlinkHops {
				return "", fmt.Errorf("%w: symlink loop detected", ErrPathOutOfBounds)
			}
			target, err := os.Readlink(next)
			if err != nil {
				return "", fmt.Errorf("%w: %v", ErrPathOutOfBounds, err)
			}
			targetRel, err := relativeLinkTarget(realRoot, filepath.Dir(next), target)
			if err != nil {
				return "", fmt.Errorf("%w: %v", ErrPathOutOfBounds, err)
			}
			resolvedTarget, err := safeResolvePath(realRoot, targetRel, hops)
			if err != nil {
				return "", err
			}
			cur = resolvedTarget
			continue
		}

		cur = next
	}

	cur = filepath.Clean(cur)
	if !isWithinRoot(realRoot, cur) {
		return "", fmt.Errorf("%w: %q escapes project root", ErrPathOutOfBounds, relPath)
	}

	// Final defense-in-depth: if the target exists on disk, verify via EvalSymlinks.
	if finalReal, err := filepath.EvalSymlinks(cur); err == nil {
		finalReal = filepath.Clean(finalReal)
		if !isWithinRoot(realRoot, finalReal) {
			return "", fmt.Errorf("%w: resolved path escapes project root", ErrPathOutOfBounds)
		}
		finalRel, err := filepath.Rel(realRoot, finalReal)
		if err != nil || hasCredentialSegment(finalRel) {
			return "", fmt.Errorf("%w: resolved credential directory is forbidden", ErrPathOutOfBounds)
		}
		return finalReal, nil
	}

	return cur, nil
}

func isLinkOrJunction(m os.FileMode) bool {
	return m&os.ModeSymlink != 0 || (runtime.GOOS == "windows" && m&os.ModeIrregular != 0)
}

// Preserve traversal segments so links followed by '..' cannot hide an escape.
func relativeLinkTarget(realRoot, parent, target string) (string, error) {
	if runtime.GOOS == "windows" {
		target = strings.ReplaceAll(target, "/", `\`)
		if strings.HasPrefix(strings.ToUpper(target), `\\?\UNC\`) {
			target = `\\` + target[8:]
		} else {
			target = strings.TrimPrefix(target, `\\?\`)
		}
	}
	if !filepath.IsAbs(target) {
		rel, err := filepath.Rel(realRoot, parent)
		if err != nil {
			return "", err
		}
		if rel == "." {
			return target, nil
		}
		return rel + string(filepath.Separator) + target, nil
	}
	if fsPathsEqual(realRoot, target) && target == filepath.Clean(target) {
		return ".", nil
	}
	prefix := strings.TrimRight(realRoot, string(filepath.Separator)) + string(filepath.Separator)
	rootPrefix, targetPrefix := prefix, target
	if runtime.GOOS == "windows" {
		rootPrefix, targetPrefix = strings.ToLower(prefix), strings.ToLower(target)
	}
	if !strings.HasPrefix(targetPrefix, rootPrefix) {
		return "", ErrPathOutOfBounds
	}
	return target[len(prefix):], nil
}

func hasCredentialSegment(p string) bool {
	for _, part := range strings.Split(strings.ReplaceAll(p, `\`, "/"), "/") {
		if strings.EqualFold(strings.TrimRight(part, ". "), ".gemini") {
			return true
		}
	}
	return false
}

func HasGeminiSegment(rel string) bool {
	return hasCredentialSegment(rel)
}

func isWithinRoot(realRoot, candidate string) bool {
	realRoot = filepath.Clean(realRoot)
	candidate = filepath.Clean(candidate)
	if runtime.GOOS == "windows" {
		if !strings.EqualFold(filepath.VolumeName(realRoot), filepath.VolumeName(candidate)) {
			return false
		}
		rLow := strings.ToLower(realRoot)
		cLow := strings.ToLower(candidate)
		if cLow == rLow {
			return true
		}
		prefix := rLow
		if !strings.HasSuffix(prefix, string(filepath.Separator)) {
			prefix += string(filepath.Separator)
		}
		return strings.HasPrefix(cLow, prefix)
	}
	if candidate == realRoot {
		return true
	}
	prefix := realRoot
	if !strings.HasSuffix(prefix, string(filepath.Separator)) {
		prefix += string(filepath.Separator)
	}
	return strings.HasPrefix(candidate, prefix)
}

func fsPathsEqual(a, b string) bool {
	ca := filepath.Clean(a)
	cb := filepath.Clean(b)
	if runtime.GOOS == "windows" {
		return strings.EqualFold(ca, cb)
	}
	return ca == cb
}

func hasWindowsDrivePrefix(p string) bool {
	if len(p) < 2 || p[1] != ':' {
		return false
	}
	c := p[0]
	return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
}

// ListFiles indexes regular files without following directory links or generated trees.
func ListFiles(ctx context.Context, projectRoot, relPath, query string, limit int) (*FileIndexResult, error) {
	ctx, cancel := context.WithTimeout(ctx, DefaultFileIndexTimeout)
	defer cancel()
	realRoot, err := resolveRealRoot(projectRoot)
	if err != nil {
		return nil, err
	}
	dir, err := SafeResolvePath(realRoot, relPath)
	if err != nil {
		return nil, err
	}
	info, err := os.Stat(dir)
	if err != nil {
		return nil, err
	}
	if !info.IsDir() {
		return nil, fmt.Errorf("%w: %s", ErrNotDirectory, relPath)
	}
	if limit <= 0 {
		limit = DefaultFileIndexLimit
	}
	if limit > MaxFileIndexLimit {
		limit = MaxFileIndexLimit
	}
	query = strings.ToLower(strings.TrimSpace(query))
	res := &FileIndexResult{Files: []IndexedFile{}}
	start := filepath.Join(realRoot, filepath.FromSlash(strings.ReplaceAll(strings.TrimSpace(relPath), `\`, "/")))
	if info, err := os.Lstat(start); err == nil && isLinkOrJunction(info.Mode()) {
		return res, ctx.Err()
	}
	visited := 0
	stop := errors.New("file index visit limit reached")
	err = filepath.WalkDir(dir, func(p string, entry os.DirEntry, walkErr error) error {
		if err := ctx.Err(); err != nil {
			return err
		}
		visited++
		if visited > MaxFileIndexVisited {
			res.Truncated = true
			return stop
		}
		if walkErr != nil {
			return walkErr
		}
		if entry.IsDir() {
			if p != realRoot && skipIndexDirectory(entry.Name()) {
				return filepath.SkipDir
			}
			if isLinkOrJunction(entry.Type()) {
				return filepath.SkipDir
			}
			return nil
		}
		rel, err := filepath.Rel(realRoot, p)
		if err != nil {
			return err
		}
		if hasCredentialSegment(rel) {
			return nil
		}
		var fi os.FileInfo
		if isLinkOrJunction(entry.Type()) {
			resolved, err := SafeResolvePath(realRoot, rel)
			if err != nil {
				return nil
			}
			fi, err = os.Stat(resolved)
			if err != nil {
				return nil
			}
		} else {
			fi, err = entry.Info()
			if err != nil {
				return err
			}
		}
		if !fi.Mode().IsRegular() {
			return nil
		}
		rel = filepath.ToSlash(rel)
		if !strings.Contains(strings.ToLower(rel), query) {
			return nil
		}
		parent := filepath.ToSlash(filepath.Dir(rel))
		if parent == "." {
			parent = ""
		}
		res.Files = append(res.Files, IndexedFile{Path: rel, Name: filepath.Base(rel), Dir: parent})
		return nil
	})
	if err != nil && !errors.Is(err, stop) {
		return nil, err
	}
	sort.Slice(res.Files, func(i, j int) bool {
		a, b := strings.ToLower(res.Files[i].Path), strings.ToLower(res.Files[j].Path)
		if a != b {
			return a < b
		}
		return res.Files[i].Path < res.Files[j].Path
	})
	res.Total = len(res.Files)
	if res.Total > limit {
		res.Files = res.Files[:limit]
		res.Truncated = true
	}
	return res, nil
}

func skipIndexDirectory(name string) bool {
	if hasCredentialSegment(name) {
		return true
	}
	switch strings.ToLower(name) {
	case ".git", ".worktrees", "node_modules", "dist", "target", "build", ".gradle", ".next", ".turbo", "__pycache__", ".venv":
		return true
	}
	return false
}

// ListTree returns sorted read-only directory entries under relPath within projectRoot.
// Symlinks pointing outside projectRoot are omitted rather than leaking external metadata.
func ListTree(projectRoot, relPath string) ([]TreeEntry, error) {
	realRoot, err := resolveRealRoot(projectRoot)
	if err != nil {
		return nil, err
	}
	resolvedDir, err := SafeResolvePath(realRoot, relPath)
	if err != nil {
		return nil, err
	}

	info, err := os.Stat(resolvedDir)
	if err != nil {
		return nil, err
	}
	if !info.IsDir() {
		return nil, fmt.Errorf("%w: %s", ErrNotDirectory, relPath)
	}

	dirEntries, err := os.ReadDir(resolvedDir)
	if err != nil {
		return nil, err
	}

	relDir, err := filepath.Rel(realRoot, resolvedDir)
	if err != nil {
		return nil, err
	}
	if relDir == "." {
		relDir = ""
	}

	entries := make([]TreeEntry, 0, len(dirEntries))
	for _, de := range dirEntries {
		name := de.Name()
		if hasCredentialSegment(name) {
			continue
		}
		entryRel := name
		if relDir != "" {
			entryRel = filepath.Join(relDir, name)
		}

		var fi os.FileInfo
		if isLinkOrJunction(de.Type()) {
			// Verify the symlink or Windows NTFS junction stays strictly inside projectRoot before exposing metadata.
			resolvedEntry, serr := SafeResolvePath(realRoot, entryRel)
			if serr != nil {
				continue
			}
			fi, err = os.Stat(resolvedEntry)
			if err != nil {
				// Skip dangling symlinks/junctions.
				continue
			}
		} else {
			fi, err = de.Info()
			if err != nil {
				continue
			}
		}

		size := fi.Size()
		if fi.IsDir() {
			size = 0
		}
		entries = append(entries, TreeEntry{
			Name:    name,
			Path:    filepath.ToSlash(entryRel),
			IsDir:   fi.IsDir(),
			Size:    size,
			ModTime: fi.ModTime().UTC(),
		})
	}

	sort.Slice(entries, func(i, j int) bool {
		if entries[i].IsDir != entries[j].IsDir {
			return entries[i].IsDir
		}
		li := strings.ToLower(entries[i].Name)
		lj := strings.ToLower(entries[j].Name)
		if li != lj {
			return li < lj
		}
		return entries[i].Name < entries[j].Name
	})

	return entries, nil
}

// ReadFile safely reads a UTF-8 text file within projectRoot up to maxBytes (defaults to 1 MiB).
// Returns ErrPathOutOfBounds on escape, ErrFileTooLarge if the file exceeds maxBytes, and
// ErrBinaryFile if NUL bytes or invalid UTF-8 sequences are detected.
func ReadFile(projectRoot, relPath string, maxBytes int64) (*FileContent, error) {
	if maxBytes <= 0 {
		maxBytes = DefaultMaxFileBytes
	}

	realRoot, err := resolveRealRoot(projectRoot)
	if err != nil {
		return nil, err
	}
	resolvedPath, err := SafeResolvePath(realRoot, relPath)
	if err != nil {
		return nil, err
	}

	info, err := os.Stat(resolvedPath)
	if err != nil {
		return nil, err
	}
	if info.IsDir() {
		return nil, fmt.Errorf("%w: %s", ErrIsDirectory, relPath)
	}
	if info.Size() > maxBytes {
		return nil, fmt.Errorf("%w: size %d exceeds limit %d", ErrFileTooLarge, info.Size(), maxBytes)
	}

	f, err := os.Open(resolvedPath)
	if err != nil {
		return nil, err
	}
	defer f.Close()

	// Read up to maxBytes+1 to enforce size limit even if the file grows concurrently.
	data, err := io.ReadAll(io.LimitReader(f, maxBytes+1))
	if err != nil {
		return nil, err
	}
	if int64(len(data)) > maxBytes {
		return nil, fmt.Errorf("%w: file exceeds limit %d", ErrFileTooLarge, maxBytes)
	}

	if isBinaryContent(data) {
		return nil, fmt.Errorf("%w: %s", ErrBinaryFile, relPath)
	}

	cleanRel, err := filepath.Rel(realRoot, resolvedPath)
	if err != nil {
		cleanRel = relPath
	}

	mimeType := "text/plain; charset=utf-8"
	if len(data) > 0 {
		mimeType = http.DetectContentType(data)
	}

	return &FileContent{
		Path:     filepath.ToSlash(cleanRel),
		Name:     filepath.Base(resolvedPath),
		Size:     int64(len(data)),
		Content:  string(data),
		ModTime:  info.ModTime().UTC(),
		MimeType: mimeType,
	}, nil
}

func isBinaryContent(data []byte) bool {
	if len(data) == 0 {
		return false
	}
	if bytes.IndexByte(data, 0) >= 0 {
		return true
	}
	return !utf8.Valid(data)
}
