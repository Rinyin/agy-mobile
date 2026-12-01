package fsgit

import (
	"bytes"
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

const maxSymlinkHops = 40

// Typed sentinel errors for filesystem and Git boundary enforcement.
var (
	ErrPathOutOfBounds = errors.New("path is outside the allowed project root")
	ErrBinaryFile      = errors.New("binary file cannot be previewed as text")
	ErrFileTooLarge    = errors.New("file exceeds maximum allowed size")
	ErrNotDirectory    = errors.New("path is not a directory")
	ErrIsDirectory     = errors.New("path is a directory, not a regular file")
	ErrNotGitRepo      = errors.New("project root is not a git repository")
)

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

	if strings.ContainsRune(relPath, 0) {
		return "", fmt.Errorf("%w: path contains NUL byte", ErrPathOutOfBounds)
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
	hops := 0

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
			hops++
			if hops > maxSymlinkHops {
				return "", fmt.Errorf("%w: symlink loop detected", ErrPathOutOfBounds)
			}
			resolvedTarget, err := resolveSymlinkTarget(next, maxSymlinkHops-hops)
			if err != nil {
				return "", fmt.Errorf("%w: %v", ErrPathOutOfBounds, err)
			}
			if !isWithinRoot(realRoot, resolvedTarget) {
				return "", fmt.Errorf("%w: symlink %q escapes project root", ErrPathOutOfBounds, relPath)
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
		return finalReal, nil
	}

	return cur, nil
}

func isLinkOrJunction(m os.FileMode) bool {
	return m&os.ModeSymlink != 0 || (runtime.GOOS == "windows" && m&os.ModeIrregular != 0)
}

// resolveSymlinkTarget resolves a symlink or Windows NTFS directory junction (including nested
// or dangling chains) to a canonical absolute path so containment checks catch all escapes.
func resolveSymlinkTarget(absPath string, remainingHops int) (string, error) {
	cur := filepath.Clean(absPath)

	var tail []string
	hops := 0
	for {
		fi, err := os.Lstat(cur)
		if err == nil {
			if isLinkOrJunction(fi.Mode()) {
				hops++
				if hops > remainingHops {
					return "", fmt.Errorf("too many symlink hops")
				}
				target, rerr := os.Readlink(cur)
				if rerr != nil {
					return "", rerr
				}
				if !filepath.IsAbs(target) {
					target = filepath.Join(filepath.Dir(cur), target)
				}
				rebuilt := target
				for i := len(tail) - 1; i >= 0; i-- {
					rebuilt = filepath.Join(rebuilt, tail[i])
				}
				cur = filepath.Clean(rebuilt)
				tail = nil
				continue
			}

			resolvedAncestor, eerr := filepath.EvalSymlinks(cur)
			if eerr != nil {
				return "", eerr
			}
			rebuilt := resolvedAncestor
			for i := len(tail) - 1; i >= 0; i-- {
				rebuilt = filepath.Join(rebuilt, tail[i])
			}
			return filepath.Clean(rebuilt), nil
		}

		if !os.IsNotExist(err) {
			return "", err
		}

		parent := filepath.Dir(cur)
		if parent == cur {
			return "", err
		}
		tail = append(tail, filepath.Base(cur))
		cur = parent
	}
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
