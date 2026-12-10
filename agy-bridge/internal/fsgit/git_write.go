package fsgit

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
	"unicode/utf8"
)

type GitBranchInfo struct {
	Name      string `json:"name"`
	ShortHash string `json:"short_hash"`
	Upstream  string `json:"upstream"`
	Current   bool   `json:"current"`
}

type GitBranchesResult struct {
	Current  string          `json:"current"`
	Detached bool            `json:"detached"`
	Branches []GitBranchInfo `json:"branches"`
}

type GitCheckoutResult struct {
	Branch string           `json:"branch"`
	Status *GitStatusResult `json:"status"`
}

type GitDiscardResult struct {
	Discarded []string         `json:"discarded"`
	Status    *GitStatusResult `json:"status"`
}

type GitCommitResult struct {
	Commit GitCommit        `json:"commit"`
	Status *GitStatusResult `json:"status"`
}

func ListGitBranches(ctx context.Context, repoDir string) (*GitBranchesResult, error) {
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
	realRoot, err := ensureGitRepo(ctx, repoDir)
	if err != nil {
		return nil, err
	}
	out, err := hardenedGitOutput(ctx, realRoot, "for-each-ref", "--format=%(HEAD)%00%(refname:short)%00%(objectname:short)%00%(upstream:short)", "refs/heads")
	if err != nil {
		return nil, err
	}
	res := &GitBranchesResult{Branches: []GitBranchInfo{}}
	for _, line := range strings.Split(strings.TrimRight(out, "\r\n"), "\n") {
		if line == "" {
			continue
		}
		fields := strings.Split(strings.TrimSuffix(line, "\r"), "\x00")
		if len(fields) != 4 {
			return nil, fmt.Errorf("invalid git branch record")
		}
		branch := GitBranchInfo{Name: fields[1], ShortHash: fields[2], Upstream: fields[3], Current: fields[0] == "*"}
		res.Branches = append(res.Branches, branch)
		if branch.Current {
			res.Current = branch.Name
		}
	}
	res.Detached = res.Current == ""
	return res, nil
}

func gitWriteError(operation, stderr string, err error) error {
	for _, fragment := range []string{"already exists", "already checked out", "already used by worktree", "would be overwritten", "unmerged", "conflict", "resolve your current index", "not a valid object name", "did not match any file(s) known to git"} {
		if strings.Contains(strings.ToLower(stderr), fragment) {
			return fmt.Errorf("%w: %s", ErrGitConflict, strings.TrimSpace(stderr))
		}
	}
	return fmt.Errorf("git %s failed: %w (%s)", operation, err, strings.TrimSpace(stderr))
}

func GitCheckout(ctx context.Context, repoDir, branch, baseRef string, create bool) (*GitCheckoutResult, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	branch, err := ValidateBranchRefName(branch)
	if err != nil {
		return nil, err
	}
	baseRef = strings.TrimSpace(baseRef)
	if baseRef != "" {
		if baseRef, err = ValidateBranchRefName(baseRef); err != nil {
			return nil, err
		}
	}
	realRoot, err := ensureGitRepo(ctx, repoDir)
	if err != nil {
		return nil, err
	}
	args := []string{"checkout"}
	if create {
		args = append(args, "-b", branch)
		if baseRef != "" {
			args = append(args, baseRef)
		}
		args = append(args, "--")
	} else {
		args = append(args, branch, "--")
	}
	if _, stderr, _, err := runHardenedGit(ctx, realRoot, nil, true, args...); err != nil {
		return nil, gitWriteError("checkout", stderr, err)
	}
	status, err := GitStatus(ctx, realRoot)
	if err != nil {
		return nil, err
	}
	return &GitCheckoutResult{Branch: branch, Status: status}, nil
}

func validatedGitPaths(realRoot string, paths []string) ([]string, error) {
	clean := make([]string, 0, len(paths))
	for _, path := range paths {
		if strings.TrimSpace(path) == "" {
			return nil, ErrInvalidPath
		}
		if _, err := SafeResolvePath(realRoot, path); err != nil {
			return nil, err
		}
		clean = append(clean, filepath.ToSlash(filepath.Clean(strings.ReplaceAll(strings.TrimSpace(path), `\`, "/"))))
	}
	return clean, nil
}

func literalGitPaths(paths []string) []string {
	args := make([]string, 0, len(paths))
	for _, path := range paths {
		args = append(args, ":(literal)"+path)
	}
	return args
}

func hasWorktreesSegment(path string) bool {
	for _, segment := range strings.Split(strings.ReplaceAll(path, `\`, "/"), "/") {
		if strings.EqualFold(strings.TrimRight(segment, ". "), ".worktrees") {
			return true
		}
	}
	return false
}

func GitStage(ctx context.Context, repoDir string, paths []string, all bool) (*GitStatusResult, error) {
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
	if all == (len(paths) > 0) {
		return nil, ErrInvalidPath
	}
	realRoot, err := ensureGitRepo(ctx, repoDir)
	if err != nil {
		return nil, err
	}
	for _, path := range paths {
		if hasWorktreesSegment(path) {
			return nil, ErrInvalidPath
		}
	}
	paths, err = validatedGitPaths(realRoot, paths)
	if err != nil {
		return nil, err
	}
	if all {
		out, stderr, _, err := runHardenedGit(ctx, realRoot, nil, true, "status", "--porcelain=v1", "-z", "--untracked-files=all")
		if err != nil {
			return nil, gitWriteError("status", stderr, err)
		}
		tokens := splitNullTerminated(out)
		for i := 0; i < len(tokens); i++ {
			record := tokens[i]
			if len(record) < 4 {
				continue
			}
			x, y := record[0], record[1]
			// Porcelain -z emits a second path token for renames and copies.
			if x == 'R' || x == 'C' || y == 'R' || y == 'C' {
				i++
			}
			path := record[3:]
			if (y != ' ' || x == '?') && !HasGeminiSegment(path) && !hasWorktreesSegment(path) {
				paths = append(paths, path)
			}
		}
	}
	batchSize := len(paths)
	if all {
		batchSize = 200
	}
	for start := 0; start < len(paths); start += batchSize {
		batch := paths[start:min(start+batchSize, len(paths))]
		args := append([]string{"add", "-A", "--"}, literalGitPaths(batch)...)
		if _, stderr, _, err := runHardenedGit(ctx, realRoot, nil, true, args...); err != nil {
			return nil, gitWriteError("add", stderr, err)
		}
	}
	if all {
		out, err := hardenedGitOutput(ctx, realRoot, "ls-files", "--cached", "-z")
		if err != nil {
			return nil, err
		}
		bad := []string{}
		for _, path := range splitNullTerminated(out) {
			if HasGeminiSegment(path) {
				bad = append(bad, path)
			}
		}
		if len(bad) > 0 {
			args := append([]string{"rm", "--cached", "--quiet", "--ignore-unmatch", "--"}, literalGitPaths(bad)...)
			if _, err := hardenedGitOutput(ctx, realRoot, args...); err != nil {
				return nil, err
			}
		}
	}
	return GitStatus(ctx, realRoot)
}

func GitUnstage(ctx context.Context, repoDir string, paths []string, all bool) (*GitStatusResult, error) {
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
	if all == (len(paths) > 0) {
		return nil, ErrInvalidPath
	}
	realRoot, err := ensureGitRepo(ctx, repoDir)
	if err != nil {
		return nil, err
	}
	paths, err = validatedGitPaths(realRoot, paths)
	if err != nil {
		return nil, err
	}
	_, stderr, code, headErr := runHardenedGit(ctx, realRoot, nil, true, "rev-parse", "--verify", "HEAD")
	args := []string{"reset", "-q", "HEAD", "--"}
	if headErr != nil {
		if code != 128 || !strings.Contains(stderr, "Needed a single revision") {
			return nil, fmt.Errorf("git HEAD probe: %w (%s)", headErr, strings.TrimSpace(stderr))
		}
		args = []string{"rm", "--cached", "-r", "--quiet", "--ignore-unmatch", "--"}
		if all {
			args = append(args, ".")
		}
	}
	args = append(args, literalGitPaths(paths)...)
	if _, stderr, _, err := runHardenedGit(ctx, realRoot, nil, true, args...); err != nil {
		return nil, gitWriteError("unstage", stderr, err)
	}
	return GitStatus(ctx, realRoot)
}

func GitDiscard(ctx context.Context, repoDir string, paths []string) (*GitDiscardResult, error) {
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
	if len(paths) == 0 {
		return nil, ErrInvalidPath
	}
	realRoot, err := ensureGitRepo(ctx, repoDir)
	if err != nil {
		return nil, err
	}
	paths, err = validatedGitPaths(realRoot, paths)
	if err != nil {
		return nil, err
	}
	pathArgs := literalGitPaths(paths)
	out, err := hardenedGitOutput(ctx, realRoot, append([]string{"ls-files", "-z", "--"}, pathArgs...)...)
	if err != nil {
		return nil, err
	}
	tracked := splitNullTerminated(out)
	out, err = hardenedGitOutput(ctx, realRoot, append([]string{"ls-files", "--others", "--exclude-standard", "-z", "--"}, pathArgs...)...)
	if err != nil {
		return nil, err
	}
	untracked := splitNullTerminated(out)
	if _, err := validatedGitPaths(realRoot, append(append([]string{}, tracked...), untracked...)); err != nil {
		return nil, err
	}
	res := &GitDiscardResult{Discarded: []string{}}
	if len(tracked) > 0 {
		args := append([]string{"checkout", "--"}, literalGitPaths(tracked)...)
		if _, err := hardenedGitOutput(ctx, realRoot, args...); err != nil {
			return nil, err
		}
		res.Discarded = append(res.Discarded, tracked...)
	}
	for _, path := range untracked {
		fullPath := filepath.Join(realRoot, filepath.FromSlash(path))
		info, err := os.Lstat(fullPath)
		if err != nil {
			return nil, err
		}
		if !info.Mode().IsRegular() && !isLinkOrJunction(info.Mode()) {
			return nil, ErrInvalidPath
		}
		if err := os.Remove(fullPath); err != nil {
			return nil, err
		}
		res.Discarded = append(res.Discarded, path)
	}
	res.Status, err = GitStatus(ctx, realRoot)
	if err != nil {
		return nil, err
	}
	return res, nil
}

// CommitGit preserves the existing GitCommit DTO name.
func CommitGit(ctx context.Context, repoDir, message string) (*GitCommitResult, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	msg := strings.TrimSpace(message)
	if msg == "" || utf8.RuneCountInString(msg) > 4096 {
		return nil, ErrInvalidRevision
	}
	realRoot, err := ensureGitRepo(ctx, repoDir)
	if err != nil {
		return nil, err
	}
	_, stderr, code, err := runHardenedGit(ctx, realRoot, nil, true, "diff", "--no-ext-diff", "--no-textconv", "--cached", "--quiet")
	if code == 0 && err == nil {
		return nil, ErrNothingToCommit
	}
	if code != 1 {
		return nil, fmt.Errorf("git staged diff: %w (%s)", err, strings.TrimSpace(stderr))
	}
	if _, stderr, _, err := runHardenedGit(ctx, realRoot, nil, false, "commit", "-m", msg); err != nil {
		return nil, gitWriteError("commit", stderr, err)
	}
	out, err := hardenedGitOutput(ctx, realRoot, "show", "--no-ext-diff", "--no-textconv", "-s", "--no-show-signature", "--format=%H%x1f%h%x1f%an%x1f%ae%x1f%aI%x1f%s", "HEAD", "--")
	if err != nil {
		return nil, err
	}
	fields := strings.SplitN(strings.TrimRight(out, "\r\n"), "\x1f", 6)
	if len(fields) != 6 {
		return nil, fmt.Errorf("invalid git commit metadata")
	}
	status, err := GitStatus(ctx, realRoot)
	if err != nil {
		return nil, err
	}
	return &GitCommitResult{Commit: GitCommit{Hash: fields[0], ShortHash: fields[1], Author: fields[2], Email: fields[3], Date: fields[4], Subject: fields[5], Message: fields[5]}, Status: status}, nil
}
