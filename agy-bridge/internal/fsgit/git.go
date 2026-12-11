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
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	// DefaultGitTimeout is enforced on every git subprocess when the caller context has no deadline.
	DefaultGitTimeout = 15 * time.Second
	// DefaultGitLogLimit is the default commit count for GitLog.
	DefaultGitLogLimit = 30
	// MaxGitLogLimit caps the maximum commit count returned by GitLog.
	MaxGitLogLimit                   = 200
	MaxUntrackedDiffFiles            = 50
	MaxUntrackedFileBytes      int64 = 256 << 10
	MaxTotalUntrackedDiffBytes       = 2 << 20
	MaxGitShowDiffBytes        = 2 << 20
	maxGitStdoutBytes          = 16 << 20 // 16 MiB stdout safety ceiling
	maxGitStderrBytes          = 1 << 20  // 1 MiB stderr safety ceiling
)

type limitedBuffer struct {
	buf   bytes.Buffer
	limit int
}

func (l *limitedBuffer) Write(p []byte) (int, error) {
	origLen := len(p)
	if l.limit > 0 {
		rem := l.limit - l.buf.Len()
		if rem <= 0 {
			return origLen, nil
		}
		if len(p) > rem {
			p = p[:rem]
		}
	}
	if _, err := l.buf.Write(p); err != nil {
		return 0, err
	}
	return origLen, nil
}

func (l *limitedBuffer) String() string {
	return l.buf.String()
}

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
	Path      string `json:"path,omitempty"`
	Staged    bool   `json:"staged"`
	Diff      string `json:"diff"`
	Truncated bool   `json:"truncated,omitempty"`
}

type GitShowResult struct {
	Hash      string `json:"hash"`
	ShortHash string `json:"short_hash"`
	Author    string `json:"author"`
	Email     string `json:"email"`
	Date      string `json:"date"`
	Subject   string `json:"subject"`
	Message   string `json:"message"`
	Body      string `json:"body"`
	Stat      string `json:"stat"`
	Diff      string `json:"diff"`
	Truncated bool   `json:"truncated"`
}

// GitCommit represents a commit entry returned by GitLog.
type GitCommit struct {
	Hash      string `json:"hash"`
	ShortHash string `json:"short_hash"`
	Author    string `json:"author"`
	Email     string `json:"email"`
	Date      string `json:"date"`
	Subject   string `json:"subject"`
	Message   string `json:"message"`
}

type numStat struct {
	added   int
	deleted int
	binary  bool
}

func runGit(ctx context.Context, dir string, args ...string) (string, string, int, error) {
	return runHardenedGit(ctx, dir, nil, true, args...)
}

func runHardenedGit(ctx context.Context, dir string, extraEnv []string, isolateConfig bool, args ...string) (string, string, int, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	timeout := DefaultGitTimeout
	if len(args) > 0 && (args[0] == "checkout" || args[0] == "commit" || args[0] == "worktree" && len(args) > 1 && args[1] != "list") {
		timeout = 30 * time.Second
	}
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	fullArgs := []string{"-c", "core.quotepath=false", "-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false", "-c", "credential.helper="}
	fullArgs = append(fullArgs, args...)

	cmd := exec.CommandContext(ctx, "git", fullArgs...)
	cmd.Dir = dir
	cmd.Stdin = bytes.NewReader(nil)
	for _, entry := range os.Environ() {
		key, _, _ := strings.Cut(entry, "=")
		switch strings.ToUpper(key) {
		case "GIT_DIR", "GIT_COMMON_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_CONFIG", "GIT_CONFIG_PARAMETERS", "GIT_CONFIG_COUNT", "GIT_CONFIG_GLOBAL", "GIT_CONFIG_SYSTEM", "GIT_CONFIG_NOSYSTEM", "GIT_EXTERNAL_DIFF", "GIT_LITERAL_PATHSPECS", "GIT_GLOB_PATHSPECS", "GIT_NOGLOB_PATHSPECS", "GIT_ICASE_PATHSPECS":
			continue
		}
		cmd.Env = append(cmd.Env, entry)
	}
	cmd.Env = append(cmd.Env,
		"GIT_TERMINAL_PROMPT=0",
		"GCM_INTERACTIVE=Never",
		"LC_ALL=C",
	)
	if isolateConfig {
		cmd.Env = append(cmd.Env, "GIT_CONFIG_GLOBAL=/dev/null", "GIT_CONFIG_NOSYSTEM=1")
	}
	cmd.Env = append(cmd.Env, extraEnv...)

	stdout := &limitedBuffer{limit: maxGitStdoutBytes}
	stderr := &limitedBuffer{limit: maxGitStderrBytes}
	cmd.Stdout = stdout
	cmd.Stderr = stderr

	err := cmd.Run()
	if err != nil && ctx.Err() != nil {
		err = ctx.Err()
	}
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

func ValidateBranchRefName(name string) (string, error) {
	name = strings.TrimSpace(name)
	if name == "" || strings.HasPrefix(name, "-") || strings.HasPrefix(name, "/") || strings.HasPrefix(name, ".") ||
		strings.HasSuffix(name, "/") || strings.HasSuffix(name, ".") || strings.Contains(name, "@{") ||
		strings.Contains(name, "..") || strings.Contains(name, "//") {
		return "", ErrInvalidRevision
	}
	for _, r := range name {
		if r <= 0x20 || r == 0x7f || unicode.IsSpace(r) || strings.ContainsRune("~^:?*[\\", r) {
			return "", ErrInvalidRevision
		}
	}
	for _, component := range strings.Split(name, "/") {
		if strings.HasPrefix(component, ".") || strings.HasSuffix(component, ".lock") {
			return "", ErrInvalidRevision
		}
	}
	return name, nil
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

// Apply exclusions inside Git, before its worktree walk or patch generation.
// glob/icase/top are supported by both Git for Windows and Linux Git. The
// conservative suffix patterns also cover NTFS trailing dots/spaces and ADS.
func safeGitPathspecs(rel string) []string {
	include := "."
	if rel != "" {
		include = ":(top,literal)" + rel
	}
	paths := []string{"--", include}
	for _, name := range []string{".gemini", ".gemini[. :]*"} {
		for _, pattern := range []string{name, name + "/**", "**/" + name, "**/" + name + "/**"} {
			paths = append(paths, ":(top,exclude,glob,icase)"+pattern)
		}
	}
	return paths
}

// GitStatus returns the current branch, staged/unstaged/untracked entries with
// added/deleted line statistics, and total dirty file count.
func GitStatus(ctx context.Context, projectRoot string) (*GitStatusResult, error) {
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return nil, err
	}

	args := append([]string{"status", "--porcelain=v1", "-b", "-z", "--untracked-files=all"}, safeGitPathspecs("")...)
	out, stderr, _, err := runGit(ctx, realRoot, args...)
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

		// Strict RL2 hygiene: exclude any .gemini path (including trailing-dot/space & ADS variants) from status listings.
		if HasGeminiSegment(filePath) || (oldPath != "" && HasGeminiSegment(oldPath)) {
			continue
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
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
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

	args := []string{"diff", "--no-ext-diff", "--no-textconv", "--no-color", "--src-prefix=a/", "--dst-prefix=b/", "--unified=3"}
	if staged {
		args = append(args, "--cached")
	}
	args = append(args, safeGitPathspecs(cleanRel)...)

	out, stderr, _, err := runGit(ctx, realRoot, args...)
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, fmt.Errorf("git diff failed: %w (%s)", err, strings.TrimSpace(stderr))
	}

	out = filterSafeGitDiff(out)
	res := &GitDiffResult{Path: cleanRel, Staged: staged, Diff: out}
	if out == "" && !staged && cleanRel != "" {
		original := filepath.Join(realRoot, filepath.FromSlash(strings.ReplaceAll(strings.TrimSpace(relPath), `\`, "/")))
		info, err := os.Lstat(original)
		if err != nil || isLinkOrJunction(info.Mode()) || !info.Mode().IsRegular() {
			return res, nil
		}
		args := append([]string{"ls-files", "--others", "--exclude-standard", "-z"}, safeGitPathspecs(cleanRel)...)
		untracked, stderr, _, err := runGit(ctx, realRoot, args...)
		if err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			return nil, fmt.Errorf("git ls-files failed: %w (%s)", err, strings.TrimSpace(stderr))
		}
		if len(splitNullTerminated(untracked)) != 0 {
			patch, truncated, err := untrackedPatch(ctx, realRoot, cleanRel)
			if err != nil {
				return nil, err
			}
			res.Diff, res.Truncated = patch, truncated
		}
	}
	if !staged && cleanRel == "" {
		args := append([]string{"ls-files", "--others", "--exclude-standard", "-z"}, safeGitPathspecs("")...)
		untracked, stderr, _, err := runGit(ctx, realRoot, args...)
		if err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			return nil, fmt.Errorf("git ls-files failed: %w (%s)", err, strings.TrimSpace(stderr))
		}
		paths := splitNullTerminated(untracked)
		sort.Strings(paths)
		var diff strings.Builder
		diff.WriteString(out)
		appended, totalBytes := 0, 0
		for _, p := range paths {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			if appended >= MaxUntrackedDiffFiles || totalBytes >= MaxTotalUntrackedDiffBytes {
				res.Truncated = true
				break
			}
			p = filepath.ToSlash(p)
			if HasGeminiSegment(p) {
				continue
			}
			patch, truncated, err := untrackedPatch(ctx, realRoot, p)
			if err != nil {
				return nil, err
			}
			if patch == "" {
				continue
			}
			if totalBytes+len(patch) > MaxTotalUntrackedDiffBytes && (diff.Len() > 0 || appended > 0) {
				res.Truncated = true
				break
			}
			if diff.Len() > 0 && !strings.HasSuffix(diff.String(), "\n") {
				diff.WriteByte('\n')
			}
			diff.WriteString(patch)
			res.Truncated = res.Truncated || truncated
			appended++
			totalBytes += len(patch)
		}
		res.Diff = diff.String()
	}

	return res, nil
}

func untrackedPatch(ctx context.Context, realRoot, p string) (string, bool, error) {
	resolved, err := SafeResolvePath(realRoot, p)
	if err != nil {
		return "", false, nil
	}
	info, err := os.Lstat(filepath.Join(realRoot, filepath.FromSlash(p)))
	if err != nil || isLinkOrJunction(info.Mode()) || !info.Mode().IsRegular() {
		return "", false, nil
	}
	f, err := os.Open(resolved)
	if err != nil {
		return "", false, fmt.Errorf("open untracked file %q: %w", p, err)
	}
	readLimit := MaxUntrackedFileBytes + 1
	if info.Size() > MaxUntrackedFileBytes {
		readLimit = 8192
	}
	data, readErr := io.ReadAll(io.LimitReader(f, readLimit))
	f.Close()
	if readErr != nil {
		return "", false, readErr
	}
	var patch strings.Builder
	fmt.Fprintf(&patch, "diff --git a/%s b/%s\nnew file mode 100644\n", p, p)
	if info.Size() > MaxUntrackedFileBytes || int64(len(data)) > MaxUntrackedFileBytes {
		sample := data
		if len(sample) > 8192 {
			sample = sample[:8192]
		}
		for start := len(sample) - 1; start >= 0 && len(sample)-start < utf8.UTFMax; start-- {
			if utf8.RuneStart(sample[start]) {
				if !utf8.FullRune(sample[start:]) {
					sample = sample[:start]
				}
				break
			}
		}
		if isBinaryContent(sample) {
			fmt.Fprintf(&patch, "Binary files /dev/null and b/%s differ\n", p)
			return patch.String(), false, nil
		}
		fmt.Fprintf(&patch, "--- /dev/null\n+++ b/%s\n@@ -0,0 +1,1 @@\n+[untracked file truncated: exceeds 256 KiB preview limit]\n", p)
		return patch.String(), true, nil
	}
	if isBinaryContent(data) {
		fmt.Fprintf(&patch, "Binary files /dev/null and b/%s differ\n", p)
		return patch.String(), false, nil
	}
	if len(data) == 0 {
		return patch.String(), false, nil
	}
	lines := strings.Split(strings.TrimSuffix(string(data), "\n"), "\n")
	fmt.Fprintf(&patch, "--- /dev/null\n+++ b/%s\n@@ -0,0 +1,%d @@\n", p, len(lines))
	for _, line := range lines {
		patch.WriteByte('+')
		patch.WriteString(line)
		patch.WriteByte('\n')
	}
	if data[len(data)-1] != '\n' {
		patch.WriteString("\\ No newline at end of file\n")
	}
	return patch.String(), false, nil
}

var commitHashPattern = regexp.MustCompile(`^[0-9a-fA-F]{4,64}$`)

// GitShow returns metadata, statistics, and a bounded patch for a commit hash.
func GitShow(ctx context.Context, projectRoot, hash string) (*GitShowResult, error) {
	hash = strings.TrimSpace(hash)
	if !commitHashPattern.MatchString(hash) {
		return nil, ErrInvalidRevision
	}
	ctx, cancel := context.WithTimeout(ctx, DefaultGitTimeout)
	defer cancel()
	realRoot, err := ensureGitRepo(ctx, projectRoot)
	if err != nil {
		return nil, err
	}
	format := "%H%x1f%h%x1f%an%x1f%ae%x1f%aI%x1f%s%x1f%b%x1e"
	args := append([]string{"show", "--no-ext-diff", "--no-textconv", "--no-show-signature", "--no-color", "--src-prefix=a/", "--dst-prefix=b/", "--stat", "--patch", "--unified=3", "--format=" + format, hash}, safeGitPathspecs("")...)
	out, stderr, _, err := runGit(ctx, realRoot, args...)
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		message := strings.ToLower(stderr)
		for _, text := range []string{"unknown revision", "bad object", "ambiguous argument"} {
			if strings.Contains(message, text) {
				return nil, fmt.Errorf("%w: %s", ErrCommitNotFound, strings.TrimSpace(stderr))
			}
		}
		return nil, fmt.Errorf("git show failed: %w (%s)", err, strings.TrimSpace(stderr))
	}
	metadata, rest, ok := strings.Cut(out, "\x1e")
	fields := strings.SplitN(metadata, "\x1f", 7)
	if !ok || len(fields) != 7 {
		return nil, fmt.Errorf("git show returned invalid metadata")
	}
	res := &GitShowResult{
		Hash: fields[0], ShortHash: fields[1], Author: fields[2], Email: fields[3],
		Date: fields[4], Subject: fields[5], Message: fields[5], Body: strings.TrimRight(fields[6], "\r\n"),
	}
	stat, diff := rest, ""
	if strings.HasPrefix(rest, "diff --git ") {
		stat, diff = "", rest
	} else if i := strings.Index(rest, "\ndiff --git "); i >= 0 {
		stat, diff = rest[:i], rest[i+1:]
	}
	res.Stat = filterSafeGitStat(strings.Trim(stat, "\r\n"))
	diff = filterSafeGitDiff(diff)
	if len(diff) > MaxGitShowDiffBytes {
		end := MaxGitShowDiffBytes
		for end > 0 && !utf8.RuneStart(diff[end]) {
			end--
		}
		diff = diff[:end]
		res.Truncated = true
	}
	res.Diff = diff
	return res, nil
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
	out, stderr, _, err := runGit(ctx, realRoot, "log", "--no-show-signature", "-n", strconv.Itoa(limit), "--format="+format)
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
			Message:   strings.TrimRight(fields[5], "\r\n"),
		})
	}
	return commits, nil
}

func splitNullTerminated(s string) []string {
	if s == "" {
		return nil
	}
	parts := make([]string, 0)
	for _, part := range strings.Split(s, "\x00") {
		if part != "" {
			parts = append(parts, part)
		}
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
	args := []string{"diff", "--no-ext-diff", "--no-textconv", "--numstat", "-z"}
	if staged {
		args = append(args, "--cached")
	}
	args = append(args, safeGitPathspecs("")...)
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
		oldPath := ""
		if path == "" {
			// Rename/copy format under -z: "added\tdeleted\t\0oldpath\0newpath\0"
			if i+2 < len(tokens) {
				oldPath = tokens[i+1]
				path = tokens[i+2]
				i += 2
			} else {
				continue
			}
		}
		if HasGeminiSegment(path) || HasGeminiSegment(oldPath) {
			continue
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
