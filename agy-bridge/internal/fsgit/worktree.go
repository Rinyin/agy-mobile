package fsgit

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"time"

	"agy-bridge/internal/config"
)

type WorktreeInfo struct {
	Path       string `json:"path"`
	Slug       string `json:"slug"`
	Branch     string `json:"branch"`
	Head       string `json:"head"`
	IsMain     bool   `json:"is_main"`
	Managed    bool   `json:"managed"`
	Locked     bool   `json:"locked"`
	Dirty      bool   `json:"dirty"`
	DirtyCount int    `json:"dirty_count"`
}

type CreateWorktreeOptions struct {
	Name         string
	Branch       string
	BaseRef      string
	CreateBranch bool
}

type DeleteWorktreeOptions struct {
	Path         string
	Force        bool
	DeleteBranch bool
}

func worktreeSlug(name string) (string, error) {
	if HasGeminiSegment(name) || strings.EqualFold(strings.TrimSpace(name), ".git") {
		return "", ErrInvalidWorktree
	}
	var b strings.Builder
	invalid := false
	for _, r := range strings.ToLower(name) {
		if r >= 'a' && r <= 'z' || r >= '0' && r <= '9' || r == '.' || r == '_' || r == '-' {
			if invalid && b.Len() > 0 {
				b.WriteByte('-')
			}
			invalid = false
			b.WriteRune(r)
		} else {
			invalid = true
		}
	}
	slug := strings.Trim(b.String(), ".-_")
	if slug == "" || len(slug) > 63 || HasGeminiSegment(slug) {
		return "", ErrInvalidWorktree
	}
	return slug, nil
}

func hardenedGitOutput(ctx context.Context, dir string, args ...string) (string, error) {
	out, stderr, _, err := runHardenedGit(ctx, dir, nil, true, args...)
	if err != nil {
		return "", fmt.Errorf("git %s failed: %w (%s)", args[0], err, strings.TrimSpace(stderr))
	}
	return out, nil
}

func gitCommonDir(ctx context.Context, realRoot string) (string, error) {
	out, stderr, _, err := runHardenedGit(ctx, realRoot, nil, true, "rev-parse", "--path-format=absolute", "--git-common-dir")
	if err != nil {
		if !strings.Contains(stderr, "unknown option") && !strings.Contains(stderr, "unrecognized option") {
			return "", fmt.Errorf("git common directory: %w (%s)", err, strings.TrimSpace(stderr))
		}
		out, err = hardenedGitOutput(ctx, realRoot, "rev-parse", "--git-common-dir")
		if err != nil {
			return "", err
		}
	}
	p := strings.TrimSpace(strings.TrimPrefix(out, "--path-format=absolute\n"))
	if !filepath.IsAbs(p) {
		p = filepath.Join(realRoot, p)
	}
	return config.ResolveSafeWorkspacePath(p)
}

func registeredWorktrees(ctx context.Context, realRoot string) ([]WorktreeInfo, error) {
	out, err := hardenedGitOutput(ctx, realRoot, "worktree", "list", "--porcelain", "-z")
	if err != nil {
		return nil, err
	}
	list := []WorktreeInfo{}
	for _, field := range strings.Split(out, "\x00") {
		switch {
		case strings.HasPrefix(field, "worktree "):
			rawPath := strings.TrimPrefix(field, "worktree ")
			path := filepath.Clean(filepath.FromSlash(rawPath))
			if _, err := config.ResolveSafeWorkspacePath(rawPath); err == nil {
				if info, err := os.Lstat(path); err == nil && info.IsDir() && !isLinkOrJunction(info.Mode()) {
					if canonical, err := filepath.EvalSymlinks(path); err == nil {
						path = canonical
					}
				}
			}
			list = append(list, WorktreeInfo{Path: path})
		case len(list) == 0:
			continue
		case strings.HasPrefix(field, "HEAD "):
			list[len(list)-1].Head = strings.TrimPrefix(field, "HEAD ")
		case strings.HasPrefix(field, "branch refs/heads/"):
			list[len(list)-1].Branch = strings.TrimPrefix(field, "branch refs/heads/")
		case field == "detached":
			list[len(list)-1].Branch = ""
		case field == "locked" || strings.HasPrefix(field, "locked "):
			list[len(list)-1].Locked = true
		}
	}
	return list, nil
}

func managedWorktreeRoot(realRoot string) (string, error) {
	base := filepath.Join(realRoot, ".worktrees")
	resolved, err := config.ResolveSafeWorkspacePath(base)
	if err != nil || !fsPathsEqual(base, resolved) || !isWithinRoot(realRoot, resolved) {
		return "", ErrInvalidWorktree
	}
	return resolved, nil
}

func pinnedWorktreeAdmin(candidate, commonDir string) (string, error) {
	marker := filepath.Join(candidate, ".git")
	info, err := os.Lstat(marker)
	if err != nil {
		return "", fmt.Errorf("%w: git marker: %v", ErrInvalidWorktree, err)
	}
	if !info.Mode().IsRegular() || isLinkOrJunction(info.Mode()) {
		return "", ErrInvalidWorktree
	}
	content, err := os.ReadFile(marker)
	if err != nil {
		return "", err
	}
	line := strings.TrimSpace(string(content))
	if !strings.HasPrefix(line, "gitdir: ") || strings.ContainsAny(line, "\r\n\x00") {
		return "", ErrInvalidWorktree
	}
	admin := strings.TrimSpace(strings.TrimPrefix(line, "gitdir: "))
	if !filepath.IsAbs(admin) {
		admin = filepath.Join(candidate, admin)
	}
	admin, err = config.ResolveSafeWorkspacePath(admin)
	if err != nil {
		return "", ErrInvalidWorktree
	}
	admin, err = filepath.EvalSymlinks(admin)
	if err != nil {
		return "", ErrInvalidWorktree
	}
	base, err := config.ResolveSafeWorkspacePath(filepath.Join(commonDir, "worktrees"))
	if err != nil || !isWithinRoot(commonDir, base) || !isWithinRoot(base, admin) || fsPathsEqual(base, admin) {
		return "", ErrInvalidWorktree
	}
	// The reverse marker pins the admin directory to this worktree, not another registered one.
	backlinkPath := filepath.Join(admin, "gitdir")
	info, err = os.Lstat(backlinkPath)
	if err != nil || !info.Mode().IsRegular() || isLinkOrJunction(info.Mode()) {
		return "", ErrInvalidWorktree
	}
	backlink, err := os.ReadFile(backlinkPath)
	if err != nil || !fsPathsEqual(strings.TrimSpace(string(backlink)), marker) {
		return "", ErrInvalidWorktree
	}
	return filepath.Clean(admin), nil
}

func verifyManagedWorktree(realRoot, commonDir, candidatePath string, list []WorktreeInfo) (string, string, WorktreeInfo, error) {
	candidate, err := config.ResolveSafeWorkspacePath(candidatePath)
	if err != nil {
		return "", "", WorktreeInfo{}, ErrInvalidWorktree
	}
	info, err := os.Lstat(filepath.Clean(strings.TrimSpace(candidatePath)))
	if os.IsNotExist(err) {
		return "", "", WorktreeInfo{}, ErrWorktreeNotFound
	}
	if err != nil {
		return "", "", WorktreeInfo{}, err
	}
	if !info.IsDir() || isLinkOrJunction(info.Mode()) {
		return "", "", WorktreeInfo{}, ErrInvalidWorktree
	}
	candidate, err = filepath.EvalSymlinks(candidate)
	if err != nil {
		return "", "", WorktreeInfo{}, ErrInvalidWorktree
	}
	base, err := managedWorktreeRoot(realRoot)
	if err != nil || !isWithinRoot(base, candidate) || fsPathsEqual(base, candidate) {
		return "", "", WorktreeInfo{}, ErrInvalidWorktree
	}
	var entry *WorktreeInfo
	for i := range list {
		if fsPathsEqual(list[i].Path, candidate) {
			entry = &list[i]
			break
		}
	}
	if entry == nil {
		return "", "", WorktreeInfo{}, ErrWorktreeNotFound
	}
	admin, err := pinnedWorktreeAdmin(candidate, commonDir)
	if err != nil {
		return "", "", WorktreeInfo{}, err
	}
	return candidate, admin, *entry, nil
}

func ResolveVerifiedWorktree(ctx context.Context, projectRoot, candidatePath string) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return "", err
	}
	commonDir, err := gitCommonDir(ctx, realRoot)
	if err != nil {
		return "", err
	}
	list, err := registeredWorktrees(ctx, realRoot)
	if err != nil {
		return "", err
	}
	target, _, _, err := verifyManagedWorktree(realRoot, commonDir, candidatePath, list)
	return target, err
}

func ListWorktrees(ctx context.Context, projectRoot string) ([]WorktreeInfo, error) {
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return nil, err
	}
	commonDir, err := gitCommonDir(ctx, realRoot)
	if err != nil {
		return nil, err
	}
	list, err := registeredWorktrees(ctx, realRoot)
	if err != nil {
		return nil, err
	}
	for i := range list {
		wt := &list[i]
		wt.IsMain = fsPathsEqual(wt.Path, realRoot)
		managed := fsPathsEqual(filepath.Dir(wt.Path), filepath.Join(realRoot, ".worktrees"))
		if managed {
			if _, _, _, pinErr := verifyManagedWorktree(realRoot, commonDir, wt.Path, list); pinErr != nil {
				continue
			}
		}
		path, err := config.ResolveSafeWorkspacePath(wt.Path)
		if err != nil {
			continue
		}
		info, err := os.Lstat(wt.Path)
		if err != nil || !info.IsDir() || isLinkOrJunction(info.Mode()) {
			continue
		}
		if managed {
			wt.Managed = true
			wt.Slug = filepath.Base(wt.Path)
		}
		out, err := hardenedGitOutput(ctx, path, "status", "--porcelain=v1", "-z", "--untracked-files=normal")
		if err != nil {
			return nil, err
		}
		tokens := splitNullTerminated(out)
		for j := 0; j < len(tokens); j++ {
			record := tokens[j]
			if len(record) < 4 {
				continue
			}
			wt.DirtyCount++
			x, y := record[0], record[1]
			// Porcelain -z emits a second path token for renames and copies.
			if x == 'R' || x == 'C' || y == 'R' || y == 'C' {
				j++
			}
		}
		wt.Dirty = wt.DirtyCount > 0
	}
	return list, nil
}

func excludeManagedWorktrees(commonDir string) error {
	path, err := config.ResolveSafeWorkspacePath(filepath.Join(commonDir, "info", "exclude"))
	if err != nil || !isWithinRoot(commonDir, path) {
		return ErrInvalidWorktree
	}
	content, err := os.ReadFile(path)
	if err != nil && !os.IsNotExist(err) {
		return err
	}
	for _, line := range strings.Split(string(content), "\n") {
		if strings.TrimSpace(line) == ".worktrees/" {
			return nil
		}
	}
	if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		return err
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0644)
	if err != nil {
		return err
	}
	suffix := ".worktrees/\n"
	if len(content) > 0 && content[len(content)-1] != '\n' {
		suffix = "\n" + suffix
	}
	_, writeErr := f.WriteString(suffix)
	closeErr := f.Close()
	return errors.Join(writeErr, closeErr)
}

func CreateWorktree(ctx context.Context, projectRoot string, opts CreateWorktreeOptions) (*WorktreeInfo, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	slug, err := worktreeSlug(opts.Name)
	if err != nil {
		return nil, err
	}
	branch := strings.TrimSpace(opts.Branch)
	if opts.CreateBranch && branch == "" {
		branch = "tern/" + slug
	}
	branch, err = ValidateBranchRefName(branch)
	if err != nil {
		return nil, err
	}
	baseRef := strings.TrimSpace(opts.BaseRef)
	if baseRef == "" {
		baseRef = "HEAD"
	}
	if _, err := ValidateBranchRefName(baseRef); err != nil {
		return nil, err
	}
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return nil, err
	}
	base, err := managedWorktreeRoot(realRoot)
	if err != nil {
		return nil, err
	}
	target := filepath.Join(base, slug)
	if _, err := os.Lstat(target); err == nil {
		return nil, ErrWorktreeExists
	} else if !os.IsNotExist(err) {
		return nil, err
	}
	commonDir, err := gitCommonDir(ctx, realRoot)
	if err != nil {
		return nil, err
	}
	if err := excludeManagedWorktrees(commonDir); err != nil {
		return nil, err
	}
	if err := os.MkdirAll(base, 0755); err != nil {
		return nil, err
	}
	args := []string{"worktree", "add"}
	if opts.CreateBranch {
		args = append(args, "-b", branch, "--", target, baseRef)
	} else {
		args = append(args, "--", target, branch)
	}
	_, stderr, _, err := runHardenedGit(ctx, realRoot, nil, true, args...)
	if err != nil {
		if strings.Contains(stderr, "already exists") && !strings.Contains(stderr, "branch") {
			return nil, fmt.Errorf("%w: %s", ErrWorktreeExists, strings.TrimSpace(stderr))
		}
		if strings.Contains(stderr, "already exists") || strings.Contains(stderr, "already checked out") || strings.Contains(stderr, "already used by worktree") {
			return nil, fmt.Errorf("%w: %s", ErrGitConflict, strings.TrimSpace(stderr))
		}
		return nil, fmt.Errorf("git worktree add: %w (%s)", err, strings.TrimSpace(stderr))
	}
	list, err := ListWorktrees(ctx, realRoot)
	if err != nil {
		return nil, err
	}
	for _, wt := range list {
		if fsPathsEqual(wt.Path, target) {
			return &wt, nil
		}
	}
	return nil, ErrWorktreeNotFound
}

func worktreeClean(ctx context.Context, target string) error {
	out, err := hardenedGitOutput(ctx, target, "status", "--porcelain=v1", "-z", "--untracked-files=normal")
	if err != nil {
		return err
	}
	if out != "" {
		return ErrWorktreeDirty
	}
	out, err = hardenedGitOutput(ctx, target, "ls-files", "-v", "-s", "-z")
	if err != nil {
		return err
	}
	for _, record := range splitNullTerminated(out) {
		metadata, path, ok := strings.Cut(record, "\t")
		fields := strings.Fields(metadata)
		if !ok || len(fields) != 4 || len(fields[0]) != 1 {
			return fmt.Errorf("invalid git index record")
		}
		flag := fields[0][0]
		if flag != 'S' && !(flag >= 'a' && flag <= 'z') {
			continue
		}
		resolved, err := SafeResolvePath(target, path)
		if err != nil {
			return err
		}
		if _, err := os.Lstat(resolved); os.IsNotExist(err) {
			return ErrWorktreeDirty
		} else if err != nil {
			return err
		}
		hash, err := hardenedGitOutput(ctx, target, "hash-object", "--", path)
		if err != nil {
			return err
		}
		if strings.TrimSpace(hash) != fields[2] {
			return ErrWorktreeDirty
		}
	}
	return nil
}

func removeWorktreeEntry(ctx context.Context, path string) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	info, err := os.Lstat(path)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	if info.IsDir() && !isLinkOrJunction(info.Mode()) {
		entries, err := os.ReadDir(path)
		if err != nil {
			return err
		}
		for _, entry := range entries {
			if HasGeminiSegment(entry.Name()) {
				return ErrInvalidWorktree
			}
			if err := removeWorktreeEntry(ctx, filepath.Join(path, entry.Name())); err != nil {
				return err
			}
		}
	}
	return os.Remove(path)
}

func removeWorktreePass(ctx context.Context, target, commonDir, admin string, identity os.FileInfo, markerRemoved *bool) error {
	info, err := os.Lstat(target)
	if os.IsNotExist(err) {
		return nil
	} else if err != nil {
		return err
	}
	if !info.IsDir() || isLinkOrJunction(info.Mode()) || !os.SameFile(info, identity) {
		return ErrInvalidWorktree
	}
	if *markerRemoved {
		return os.Remove(target)
	}
	current, err := pinnedWorktreeAdmin(target, commonDir)
	if err != nil || !fsPathsEqual(current, admin) {
		return ErrInvalidWorktree
	}
	entries, err := os.ReadDir(target)
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if entry.Name() == ".git" {
			continue
		}
		if HasGeminiSegment(entry.Name()) {
			return ErrInvalidWorktree
		}
		if err := removeWorktreeEntry(ctx, filepath.Join(target, entry.Name())); err != nil {
			return err
		}
	}
	current, err = pinnedWorktreeAdmin(target, commonDir)
	if err != nil || !fsPathsEqual(current, admin) {
		return ErrInvalidWorktree
	}
	if err := os.Remove(filepath.Join(target, ".git")); err != nil {
		return err
	}
	*markerRemoved = true
	return os.Remove(target)
}

func transientWorktreeLock(err error) bool {
	if errors.Is(err, syscall.EBUSY) || errors.Is(err, syscall.ENOTEMPTY) || errors.Is(err, syscall.EPERM) {
		return true
	}
	var errno syscall.Errno
	return runtime.GOOS == "windows" && errors.As(err, &errno) && (errno == 5 || errno == 32 || errno == 33 || errno == 145)
}

func DeleteWorktree(ctx context.Context, projectRoot string, opts DeleteWorktreeOptions) error {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return err
	}
	commonDir, err := gitCommonDir(ctx, realRoot)
	if err != nil {
		return err
	}
	list, err := registeredWorktrees(ctx, realRoot)
	if err != nil {
		return err
	}
	target, admin, wt, err := verifyManagedWorktree(realRoot, commonDir, opts.Path, list)
	if err != nil {
		return err
	}
	if _, err := os.Lstat(filepath.Join(admin, "locked")); err == nil || wt.Locked {
		return ErrWorktreeLocked
	} else if !os.IsNotExist(err) {
		return err
	}
	for _, other := range list {
		if !fsPathsEqual(other.Path, target) && isWithinRoot(target, other.Path) {
			return ErrInvalidWorktree
		}
	}
	if !opts.Force {
		if err := worktreeClean(ctx, target); err != nil {
			return err
		}
	}
	identity, err := os.Lstat(target)
	if err != nil {
		return err
	}
	markerRemoved := false
	delays := []time.Duration{250 * time.Millisecond, 500 * time.Millisecond, time.Second, 2 * time.Second}
	for attempt := 0; ; attempt++ {
		err = removeWorktreePass(ctx, target, commonDir, admin, identity, &markerRemoved)
		if err == nil {
			break
		}
		if !transientWorktreeLock(err) || attempt == len(delays) {
			return err
		}
		timer := time.NewTimer(delays[attempt])
		select {
		case <-ctx.Done():
			timer.Stop()
			return ctx.Err()
		case <-timer.C:
		}
	}
	if _, err := hardenedGitOutput(ctx, realRoot, "worktree", "prune"); err != nil {
		return err
	}
	if opts.DeleteBranch && wt.Branch != "" {
		for _, other := range list {
			if fsPathsEqual(other.Path, realRoot) && other.Branch == wt.Branch {
				return nil
			}
		}
		flag := "-d"
		if opts.Force {
			flag = "-D"
		}
		if _, stderr, _, err := runHardenedGit(ctx, realRoot, nil, true, "branch", flag, "--", wt.Branch); err != nil {
			return fmt.Errorf("%w: %s", ErrGitConflict, strings.TrimSpace(stderr))
		}
	}
	return nil
}
