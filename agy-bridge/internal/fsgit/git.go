package fsgit

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const (
	// DefaultGitTimeout is enforced on every git subprocess when the caller context has no deadline.
	DefaultGitTimeout = 15 * time.Second
	// DefaultGitLogLimit is the default commit count for GitLog.
	DefaultGitLogLimit = 30
	// MaxGitLogLimit caps the maximum commit count returned by GitLog.
	MaxGitLogLimit = 200
)

// GitFileChange describes a single file entry from GitStatus.
type GitFileChange struct {
	Path           string `json:"path"`
	OldPath        string `json:"old_path,omitempty"`
	Status         string `json:"status"`
	IndexStatus    string `json:"index_status,omitempty"`
	WorkTreeStatus string `json:"worktree_status,omitempty"`
	Staged         bool   `json:"staged"`
	Added          int    `json:"added"`
	Deleted        int    `json:"deleted"`
	Binary         bool   `json:"binary,omitempty"`
}

// GitStatusResult represents structured read-only repository status and line stats.
type GitStatusResult struct {
	Branch     string          `json:"branch"`
	Upstream   string          `json:"upstream,omitempty"`
	Ahead      int             `json:"ahead"`
	Behind     int             `json:"behind"`
	Clean      bool            `json:"clean"`
	DirtyCount int             `json:"dirty_count"`
	Staged     []GitFileChange `json:"staged"`
	Unstaged   []GitFileChange `json:"unstaged"`
	Untracked  []GitFileChange `json:"untracked"`
}

// GitDiffResult wraps the Unified Diff output returned by GitDiff.
type GitDiffResult struct {
	Path   string `json:"path,omitempty"`
	Staged bool   `json:"staged"`
	Diff   string `json:"diff"`
}

// GitCommit represents a commit entry returned by GitLog.
type GitCommit struct {
	Hash      string `json:"hash"`
	ShortHash string `json:"short_hash"`
	Author    string `json:"author"`
	Email     string `json:"email,omitempty"`
	Date      string `json:"date"`
	Subject   string `json:"subject"`
}

type numStat struct {
	added   int
	deleted int
	binary  bool
}

func runGit(ctx context.Context, dir string, args ...string) (string, string, int, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	var cancel context.CancelFunc
	if _, hasDeadline := ctx.Deadline(); !hasDeadline {
		ctx, cancel = context.WithTimeout(ctx, DefaultGitTimeout)
		defer cancel()
	}

	fullArgs := make([]string, 0, len(args)+2)
	fullArgs = append(fullArgs, "-c", "core.quotepath=false")
	fullArgs = append(fullArgs, args...)

	cmd := exec.CommandContext(ctx, "git", fullArgs...)
	cmd.Dir = dir
	cmd.Stdin = bytes.NewReader(nil)
	cmd.Env = append(os.Environ(),
		"GIT_TERMINAL_PROMPT=0",
		"LC_ALL=C",
	)

	var stdout, stderr bytes.Buffer
	cmd.Stdout = &stdout
	cmd.Stderr = &stderr

	err := cmd.Run()
	exitCode := 0
	if err != nil {
		var exitErr *exec.ExitError
		if errors.As(err, &exitErr) {
			exitCode = exitErr.ExitCode()
		} else {
			exitCode = -1
		}
	}
	return stdout.String(), stderr.String(), exitCode, err
}

func ensureGitRepo(ctx context.Context, projectRoot string) (string, error) {
	realRoot, err := resolveRealRoot(projectRoot)
	if err != nil {
		return "", err
	}
	out, stderr, _, err := runGit(ctx, realRoot, "rev-parse", "--is-inside-work-tree")
	if err != nil || strings.TrimSpace(out) != "true" {
		if ctx != nil && ctx.Err() != nil {
			return "", ctx.Err()
		}
		return "", fmt.Errorf("%w: %s", ErrNotGitRepo, strings.TrimSpace(stderr))
	}
	return realRoot, nil
}

// GitStatus returns the current branch, staged/unstaged/untracked entries with
// added/deleted line statistics, and total dirty file count.
func GitStatus(ctx context.Context, projectRoot string) (*GitStatusResult, error) {
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return nil, err
	}

	out, stderr, _, err := runGit(ctx, realRoot, "status", "--porcelain=v1", "-b", "-z", "--untracked-files=all")
	if err != nil {
		return nil, fmt.Errorf("git status failed: %w (%s)", err, strings.TrimSpace(stderr))
	}

	res := &GitStatusResult{
		Staged:    []GitFileChange{},
		Unstaged:  []GitFileChange{},
		Untracked: []GitFileChange{},
	}

	dirtyPaths := make(map[string]struct{})
	tokens := splitNullTerminated(out)
	for i := 0; i < len(tokens); i++ {
		tok := tokens[i]
		if tok == "" {
			continue
		}
		if i == 0 && strings.HasPrefix(tok, "## ") {
			parseBranchHeader(tok[3:], res)
			continue
		}
		if len(tok) < 3 {
			continue
		}

		x := tok[0]
		y := tok[1]
		filePath := tok[3:]
		oldPath := ""

		// In porcelain -z, rename/copy entries emit destination path first, then source path in the next NUL token.
		if x == 'R' || x == 'C' || y == 'R' || y == 'C' {
			if i+1 < len(tokens) {
				oldPath = tokens[i+1]
				i++
			}
		}

		dirtyPaths[filePath] = struct{}{}

		if x == '?' && y == '?' {
			added, binary := countUntrackedLines(realRoot, filePath)
			res.Untracked = append(res.Untracked, GitFileChange{
				Path:           filePath,
				Status:         "untracked",
				IndexStatus:    "?",
				WorkTreeStatus: "?",
				Staged:         false,
				Added:          added,
				Binary:         binary,
			})
			continue
		}

		if x != ' ' && x != '?' {
			res.Staged = append(res.Staged, GitFileChange{
				Path:           filePath,
				OldPath:        oldPath,
				Status:         mapStatusCode(x),
				IndexStatus:    string(x),
				WorkTreeStatus: strings.TrimSpace(string(y)),
				Staged:         true,
			})
		}
		if y != ' ' && y != '?' {
			res.Unstaged = append(res.Unstaged, GitFileChange{
				Path:           filePath,
				OldPath:        oldPath,
				Status:         mapStatusCode(y),
				IndexStatus:    strings.TrimSpace(string(x)),
				WorkTreeStatus: string(y),
				Staged:         false,
			})
		}
	}

	// Populate added/deleted line counts for staged and unstaged entries.
	if len(res.Staged) > 0 {
		stagedStats := collectNumStat(ctx, realRoot, true)
		for i := range res.Staged {
			if st, ok := stagedStats[res.Staged[i].Path]; ok {
				res.Staged[i].Added = st.added
				res.Staged[i].Deleted = st.deleted
				res.Staged[i].Binary = st.binary
			}
		}
	}
	if len(res.Unstaged) > 0 {
		unstagedStats := collectNumStat(ctx, realRoot, false)
		for i := range res.Unstaged {
			if st, ok := unstagedStats[res.Unstaged[i].Path]; ok {
				res.Unstaged[i].Added = st.added
				res.Unstaged[i].Deleted = st.deleted
				res.Unstaged[i].Binary = st.binary
			}
		}
	}

	// If branch is detached or empty, try resolving a short commit hash for clarity.
	if res.Branch == "" {
		if bOut, _, _, bErr := runGit(ctx, realRoot, "rev-parse", "--abbrev-ref", "HEAD"); bErr == nil {
			res.Branch = strings.TrimSpace(bOut)
		}
	}

	res.DirtyCount = len(dirtyPaths)
	res.Clean = res.DirtyCount == 0
	return res, nil
}

// GitDiff returns standard Unified Diff for either the whole workspace or a specific relPath.
// When relPath is non-empty, it is strictly validated via SafeResolvePath before invoking git.
func GitDiff(ctx context.Context, projectRoot, relPath string, staged bool) (*GitDiffResult, error) {
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return nil, err
	}

	cleanRel := ""
	if strings.TrimSpace(relPath) != "" {
		resolved, err := SafeResolvePath(realRoot, relPath)
		if err != nil {
			return nil, err
		}
		rel, err := filepath.Rel(realRoot, resolved)
		if err != nil {
			return nil, fmt.Errorf("%w: %v", ErrPathOutOfBounds, err)
		}
		if rel != "." {
			cleanRel = filepath.ToSlash(rel)
		}
	}

	args := []string{"diff", "--no-color", "--unified=3"}
	if staged {
		args = append(args, "--cached")
	}
	if cleanRel != "" {
		args = append(args, "--", cleanRel)
	}

	out, stderr, _, err := runGit(ctx, realRoot, args...)
	if err != nil {
		return nil, fmt.Errorf("git diff failed: %w (%s)", err, strings.TrimSpace(stderr))
	}

	// If requesting an unstaged diff for a single untracked file, generate a unified diff
	// against /dev/null so UI diff viewers can inspect new untracked files seamlessly.
	if out == "" && !staged && cleanRel != "" {
		untrackedOut, _, _, uErr := runGit(ctx, realRoot, "ls-files", "--others", "--exclude-standard", "--", cleanRel)
		if uErr == nil && strings.TrimSpace(untrackedOut) != "" {
			// git diff --no-index exits with status 1 when differences are found.
			niOut, _, exitCode, niErr := runGit(ctx, realRoot, "diff", "--no-index", "--no-color", "--unified=3", "--", "/dev/null", cleanRel)
			if niErr == nil || exitCode == 1 {
				out = niOut
			}
		}
	}

	return &GitDiffResult{
		Path:   cleanRel,
		Staged: staged,
		Diff:   out,
	}, nil
}

// GitLog returns recent commits (newest first) in projectRoot.
// Returns an empty slice (not an error) for repositories with zero commits.
func GitLog(ctx context.Context, projectRoot string, limit int) ([]GitCommit, error) {
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return nil, err
	}

	if limit <= 0 {
		limit = DefaultGitLogLimit
	}
	if limit > MaxGitLogLimit {
		limit = MaxGitLogLimit
	}

	format := "%H%x1f%h%x1f%an%x1f%ae%x1f%aI%x1f%s%x1e"
	out, stderr, _, err := runGit(ctx, realRoot, "log", "-n", strconv.Itoa(limit), "--format="+format)
	if err != nil {
		lowerErr := strings.ToLower(stderr)
		if strings.Contains(lowerErr, "does not have any commits yet") ||
			strings.Contains(lowerErr, "your current branch") && strings.Contains(lowerErr, "does not have any commits") ||
			strings.Contains(lowerErr, "bad default revision 'head'") {
			return []GitCommit{}, nil
		}
		return nil, fmt.Errorf("git log failed: %w (%s)", err, strings.TrimSpace(stderr))
	}

	commits := []GitCommit{}
	for _, rec := range strings.Split(out, "\x1e") {
		rec = strings.TrimLeft(rec, "\r\n")
		if rec == "" {
			continue
		}
		fields := strings.Split(rec, "\x1f")
		if len(fields) < 6 {
			continue
		}
		commits = append(commits, GitCommit{
			Hash:      fields[0],
			ShortHash: fields[1],
			Author:    fields[2],
			Email:     fields[3],
			Date:      fields[4],
			Subject:   strings.TrimRight(fields[5], "\r\n"),
		})
	}
	return commits, nil
}

func splitNullTerminated(s string) []string {
	if s == "" {
		return nil
	}
	parts := strings.Split(s, "\x00")
	if len(parts) > 0 && parts[len(parts)-1] == "" {
		parts = parts[:len(parts)-1]
	}
	return parts
}

func parseBranchHeader(header string, res *GitStatusResult) {
	h := strings.TrimSpace(header)
	if strings.HasPrefix(h, "No commits yet on ") {
		res.Branch = strings.TrimSpace(strings.TrimPrefix(h, "No commits yet on "))
		return
	}
	if strings.HasPrefix(h, "Initial commit on ") {
		res.Branch = strings.TrimSpace(strings.TrimPrefix(h, "Initial commit on "))
		return
	}
	if strings.HasPrefix(h, "HEAD (no branch)") {
		res.Branch = "HEAD"
		return
	}

	// Format: <branch>...<upstream> [ahead N, behind M]
	branchPart := h
	if idx := strings.Index(h, " ["); idx >= 0 {
		trackInfo := strings.TrimSuffix(h[idx+2:], "]")
		branchPart = h[:idx]
		for _, part := range strings.Split(trackInfo, ",") {
			p := strings.TrimSpace(part)
			if strings.HasPrefix(p, "ahead ") {
				if n, err := strconv.Atoi(strings.TrimPrefix(p, "ahead ")); err == nil {
					res.Ahead = n
				}
			} else if strings.HasPrefix(p, "behind ") {
				if n, err := strconv.Atoi(strings.TrimPrefix(p, "behind ")); err == nil {
					res.Behind = n
				}
			}
		}
	}

	if dotIdx := strings.Index(branchPart, "..."); dotIdx >= 0 {
		res.Branch = strings.TrimSpace(branchPart[:dotIdx])
		res.Upstream = strings.TrimSpace(branchPart[dotIdx+3:])
	} else {
		res.Branch = strings.TrimSpace(branchPart)
	}
}

func mapStatusCode(code byte) string {
	switch code {
	case 'M':
		return "modified"
	case 'A':
		return "added"
	case 'D':
		return "deleted"
	case 'R':
		return "renamed"
	case 'C':
		return "copied"
	case 'U':
		return "unmerged"
	case 'T':
		return "typechange"
	default:
		return "modified"
	}
}

func collectNumStat(ctx context.Context, realRoot string, staged bool) map[string]numStat {
	args := []string{"diff", "--numstat", "-z"}
	if staged {
		args = append(args, "--cached")
	}
	out, _, _, err := runGit(ctx, realRoot, args...)
	if err != nil || out == "" {
		return nil
	}

	stats := make(map[string]numStat)
	tokens := splitNullTerminated(out)
	for i := 0; i < len(tokens); i++ {
		tok := tokens[i]
		if tok == "" {
			continue
		}
		parts := strings.SplitN(tok, "\t", 3)
		if len(parts) < 3 {
			continue
		}
		var st numStat
		if parts[0] == "-" || parts[1] == "-" {
			st.binary = true
		} else {
			st.added, _ = strconv.Atoi(parts[0])
			st.deleted, _ = strconv.Atoi(parts[1])
		}

		path := parts[2]
		if path == "" {
			// Rename/copy format under -z: "added\tdeleted\t\0oldpath\0newpath\0"
			if i+2 < len(tokens) {
				path = tokens[i+2]
				i += 2
			} else {
				continue
			}
		}
		stats[path] = st
	}
	return stats
}

func countUntrackedLines(realRoot, relPath string) (int, bool) {
	resolved, err := SafeResolvePath(realRoot, relPath)
	if err != nil {
		return 0, false
	}
	info, err := os.Stat(resolved)
	if err != nil || info.IsDir() {
		return 0, false
	}
	if info.Size() > DefaultMaxFileBytes {
		return 0, false
	}
	f, err := os.Open(resolved)
	if err != nil {
		return 0, false
	}
	defer f.Close()

	data, err := io.ReadAll(io.LimitReader(f, DefaultMaxFileBytes))
	if err != nil || len(data) == 0 {
		return 0, false
	}
	if isBinaryContent(data) {
		return 0, true
	}
	lines := bytes.Count(data, []byte{'\n'})
	if data[len(data)-1] != '\n' {
		lines++
	}
	return lines, false
}
