package fsgit

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"

	"agy-bridge/internal/config"
)

const (
	MaxCheckpointsPerSession     = 30
	MaxCheckpointDiffBytes       = 2 << 20
	DefaultCheckpointHookTimeout = 5 * time.Second
)

var (
	ErrCheckpointNotFound = errors.New("checkpoint not found")
	ErrInvalidCheckpoint  = errors.New("invalid checkpoint identifier")
	ErrForbiddenPath      = config.ErrForbiddenPath

	checkpointSessionPattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,80}$`)
	checkpointTurnPattern    = regexp.MustCompile(`^[A-Za-z0-9_-]{1,64}$`)
	checkpointLocks          = struct {
		sync.Mutex
		entries map[string]*checkpointSessionLock
	}{entries: make(map[string]*checkpointSessionLock)}
)

type CheckpointInfo struct {
	TurnID       string `json:"turn_id"`
	Ref          string `json:"ref"`
	Commit       string `json:"commit"`
	BaseCommit   string `json:"base_commit"`
	FilesChanged int    `json:"files_changed"`
	Additions    int    `json:"additions"`
	Deletions    int    `json:"deletions"`
	CreatedAt    string `json:"created_at"`
	Phase        string `json:"phase,omitempty"`
}

type CheckpointDiffResult struct {
	TurnID       string `json:"turn_id"`
	BaseCommit   string `json:"base_commit"`
	Commit       string `json:"commit"`
	FilesChanged int    `json:"files_changed"`
	Additions    int    `json:"additions"`
	Deletions    int    `json:"deletions"`
	Diff         string `json:"diff"`
	Truncated    bool   `json:"truncated"`
}

type CheckpointRestoreResult struct {
	RestoredTurnID string `json:"restored_turn_id"`
	UndoTurnID     string `json:"undo_turn_id"`
	Commit         string `json:"commit"`
}

type checkpointSessionLock struct {
	token chan struct{}
	users int
}

func validateCheckpointIDs(sessionID, turnID string) error {
	if !checkpointSessionPattern.MatchString(sessionID) || sessionID == "." || sessionID == ".." || strings.HasPrefix(sessionID, "-") {
		return ErrInvalidCheckpoint
	}
	if turnID != "" && (!checkpointTurnPattern.MatchString(turnID) || strings.HasPrefix(turnID, "-")) {
		return ErrInvalidCheckpoint
	}
	return nil
}

func checkpointContext(ctx context.Context, timeout time.Duration) (context.Context, context.CancelFunc) {
	if ctx == nil {
		ctx = context.Background()
	}
	return context.WithTimeout(ctx, timeout)
}

func lockCheckpointSession(ctx context.Context, sessionID string) (func(), error) {
	checkpointLocks.Lock()
	entry := checkpointLocks.entries[sessionID]
	if entry == nil {
		entry = &checkpointSessionLock{token: make(chan struct{}, 1)}
		entry.token <- struct{}{}
		checkpointLocks.entries[sessionID] = entry
	}
	entry.users++
	checkpointLocks.Unlock()
	release := func() {
		checkpointLocks.Lock()
		entry.users--
		if entry.users == 0 {
			delete(checkpointLocks.entries, sessionID)
		}
		checkpointLocks.Unlock()
	}
	select {
	case <-ctx.Done():
		release()
		return nil, ctx.Err()
	case <-entry.token:
		return func() {
			entry.token <- struct{}{}
			release()
		}, nil
	}
}

func checkpointRepository(ctx context.Context, cwd string) (string, string, error) {
	safeRoot, err := config.ResolveSafeWorkspacePath(cwd)
	if err != nil {
		return "", "", err
	}
	realRoot, err := ensureGitRepo(ctx, safeRoot)
	if err != nil {
		return "", "", err
	}
	commonDir, err := gitCommonDir(ctx, realRoot)
	return realRoot, commonDir, err
}

func checkpointRefPrefix(sessionID string) string {
	return "refs/tern/checkpoints/" + sessionID + "/"
}

func checkpointGitOutput(ctx context.Context, root string, env []string, args ...string) (string, error) {
	out, stderr, _, err := runHardenedGit(ctx, root, env, true, args...)
	if err != nil {
		return "", fmt.Errorf("git %s failed: %w (%s)", args[0], err, strings.TrimSpace(stderr))
	}
	return out, nil
}

func resolveCheckpointCommit(ctx context.Context, root, ref string) (string, bool, error) {
	out, stderr, code, err := runHardenedGit(ctx, root, nil, true, "rev-parse", "--verify", "--quiet", "--end-of-options", ref+"^{commit}")
	if err != nil {
		if code == 1 {
			return "", false, nil
		}
		return "", false, fmt.Errorf("git checkpoint revision: %w (%s)", err, strings.TrimSpace(stderr))
	}
	return strings.TrimSpace(out), true, nil
}

func checkpointScratchFile(path string) (os.FileInfo, error) {
	resolved, err := config.ResolveSafeWorkspacePath(path)
	if err != nil {
		return nil, err
	}
	if !fsPathsEqual(path, resolved) {
		return nil, ErrForbiddenPath
	}
	info, err := os.Lstat(path)
	if os.IsNotExist(err) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() || isLinkOrJunction(info.Mode()) {
		return nil, ErrForbiddenPath
	}
	return info, nil
}

func checkpointIndexPath(ctx context.Context, root, commonDir, sessionID string, create bool) (string, error) {
	dir := filepath.Join(commonDir, "tern-checkpoint-indexes")
	resolved, err := config.ResolveSafeWorkspacePath(dir)
	if err != nil {
		return "", err
	}
	if !fsPathsEqual(dir, resolved) || !isWithinRoot(commonDir, resolved) {
		return "", ErrForbiddenPath
	}
	if create {
		if err := os.Mkdir(dir, 0700); err != nil && !os.IsExist(err) {
			return "", err
		}
	}
	info, err := os.Lstat(dir)
	if err != nil && !os.IsNotExist(err) {
		return "", err
	}
	if err == nil {
		if !info.IsDir() || isLinkOrJunction(info.Mode()) {
			return "", ErrForbiddenPath
		}
		if create {
			if err := os.Chmod(dir, 0700); err != nil {
				return "", err
			}
		}
	}
	path := filepath.Join(dir, sessionID+".idx")
	indexInfo, err := checkpointScratchFile(path)
	if err != nil {
		return "", err
	}
	lockInfo, err := checkpointScratchFile(path + ".lock")
	if err != nil {
		return "", err
	}
	if indexInfo != nil || lockInfo != nil {
		out, err := hardenedGitOutput(ctx, root, "rev-parse", "--git-path", "index")
		if err != nil {
			return "", err
		}
		userIndex := strings.TrimSpace(out)
		if !filepath.IsAbs(userIndex) {
			userIndex = filepath.Join(root, userIndex)
		}
		for _, candidate := range []string{filepath.Join(commonDir, "index"), userIndex} {
			candidate, err = config.ResolveSafeWorkspacePath(candidate)
			if err != nil {
				return "", err
			}
			userInfo, err := os.Stat(candidate)
			if os.IsNotExist(err) {
				continue
			}
			if err != nil {
				return "", err
			}
			if indexInfo != nil && os.SameFile(indexInfo, userInfo) || lockInfo != nil && os.SameFile(lockInfo, userInfo) {
				return "", ErrForbiddenPath
			}
		}
	}
	return path, nil
}

func checkpointChangedPaths(status string) []string {
	paths := []string{}
	tokens := splitNullTerminated(status)
	for i := 0; i < len(tokens); i++ {
		record := tokens[i]
		if len(record) < 4 {
			continue
		}
		x, y := record[0], record[1]
		path := record[3:]
		if (y != ' ' || x == '?') && !HasGeminiSegment(path) && !hasWorktreesSegment(path) {
			paths = append(paths, path)
		}
		if x == 'R' || x == 'C' || y == 'R' || y == 'C' {
			if i+1 < len(tokens) {
				i++
				path = tokens[i]
				if (y == 'R' || y == 'C') && !HasGeminiSegment(path) && !hasWorktreesSegment(path) {
					paths = append(paths, path)
				}
			}
		}
	}
	return paths
}

func checkpointForbiddenPaths(paths string) []string {
	bad := []string{}
	for _, path := range splitNullTerminated(paths) {
		if HasGeminiSegment(path) || hasWorktreesSegment(path) {
			bad = append(bad, path)
		}
	}
	return bad
}

func checkpointSafeDiffPaths(ctx context.Context, root, base, commit, relPath string) ([]string, error) {
	if base == commit {
		return []string{}, nil
	}
	args := []string{"diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--name-only", "-z", base, commit, "--"}
	if relPath != "" {
		args = append(args, literalGitPaths([]string{relPath})...)
	}
	out, err := hardenedGitOutput(ctx, root, args...)
	if err != nil {
		return nil, err
	}
	paths := []string{}
	for _, path := range splitNullTerminated(out) {
		if !HasGeminiSegment(path) && !hasWorktreesSegment(path) {
			paths = append(paths, path)
		}
	}
	return paths, nil
}

func checkpointStats(ctx context.Context, root, base, commit string, paths []string) (int, int, int, error) {
	files, additions, deletions := 0, 0, 0
	for start := 0; start < len(paths); start += 200 {
		args := append([]string{"diff", "--no-ext-diff", "--no-textconv", "--numstat", base, commit, "--"}, literalGitPaths(paths[start:min(start+200, len(paths))])...)
		out, err := hardenedGitOutput(ctx, root, args...)
		if err != nil {
			return 0, 0, 0, err
		}
		for _, line := range strings.Split(out, "\n") {
			fields := strings.SplitN(line, "\t", 3)
			if len(fields) != 3 {
				continue
			}
			files++
			if fields[0] == "-" && fields[1] == "-" {
				continue
			}
			added, err := strconv.Atoi(fields[0])
			if err != nil {
				return 0, 0, 0, fmt.Errorf("invalid checkpoint addition count: %w", err)
			}
			deleted, err := strconv.Atoi(fields[1])
			if err != nil {
				return 0, 0, 0, fmt.Errorf("invalid checkpoint deletion count: %w", err)
			}
			additions += added
			deletions += deleted
		}
	}
	return files, additions, deletions, nil
}

func checkpointInfo(ctx context.Context, root, turnID, ref, commit, base, phase, createdAt string) (*CheckpointInfo, error) {
	info := &CheckpointInfo{TurnID: turnID, Ref: ref, Commit: commit, BaseCommit: base, CreatedAt: createdAt, Phase: phase}
	if base == commit {
		return info, nil
	}
	paths, err := checkpointSafeDiffPaths(ctx, root, base, commit, "")
	if err != nil {
		return nil, err
	}
	files, additions, deletions, err := checkpointStats(ctx, root, base, commit, paths)
	if err != nil {
		return nil, err
	}
	info.FilesChanged, info.Additions, info.Deletions = files, additions, deletions
	return info, nil
}

func checkpointPhase(turnID string) string {
	if strings.HasSuffix(turnID, "_pre") {
		return "pre"
	}
	if strings.HasPrefix(turnID, "pre_restore_") {
		return "pre_restore"
	}
	return "post"
}

func checkpointCommitMetadata(ctx context.Context, root, commit string) (string, string, error) {
	out, err := hardenedGitOutput(ctx, root, "show", "--no-ext-diff", "--no-textconv", "--no-show-signature", "-s", "--format=%P%x00%cI", commit, "--")
	if err != nil {
		return "", "", err
	}
	parents, createdAt, ok := strings.Cut(strings.TrimRight(out, "\r\n"), "\x00")
	if !ok {
		return "", "", fmt.Errorf("invalid checkpoint commit metadata")
	}
	created, err := time.Parse(time.RFC3339, createdAt)
	if err != nil {
		return "", "", err
	}
	return parents, created.UTC().Format(time.RFC3339), nil
}

func checkpointBase(ctx context.Context, root, sessionID, turnID, commit, parents string) (string, error) {
	if fields := strings.Fields(parents); len(fields) > 0 {
		return fields[0], nil
	}
	pre, exists, err := resolveCheckpointCommit(ctx, root, checkpointRefPrefix(sessionID)+turnID+"_pre")
	if err != nil {
		return "", err
	}
	if exists {
		return pre, nil
	}
	return commit, nil
}

func retainCheckpoints(ctx context.Context, root, sessionID string) error {
	out, err := hardenedGitOutput(ctx, root, "for-each-ref", "--sort=-refname", "--sort=-creatordate", "--format=%(refname)", checkpointRefPrefix(sessionID))
	if err != nil {
		return err
	}
	refs := strings.Fields(out)
	for _, ref := range refs[min(MaxCheckpointsPerSession, len(refs)):] {
		if _, err := hardenedGitOutput(ctx, root, "-c", "core.logAllRefUpdates=false", "update-ref", "--no-deref", "-d", ref); err != nil {
			return err
		}
	}
	return nil
}

func CaptureCheckpoint(ctx context.Context, cwd, sessionID, turnID, parentRef, phase string) (*CheckpointInfo, bool, error) {
	if err := validateCheckpointIDs(sessionID, turnID); err != nil || turnID == "" {
		return nil, false, ErrInvalidCheckpoint
	}
	ctx, cancel := checkpointContext(ctx, 15*time.Second)
	defer cancel()
	unlock, err := lockCheckpointSession(ctx, sessionID)
	if err != nil {
		return nil, false, err
	}
	defer unlock()
	root, commonDir, err := checkpointRepository(ctx, cwd)
	if err != nil {
		return nil, false, err
	}
	return captureCheckpointUnlocked(ctx, root, commonDir, sessionID, turnID, parentRef, phase)
}

func captureCheckpointUnlocked(ctx context.Context, root, commonDir, sessionID, turnID, parentRef, phase string) (*CheckpointInfo, bool, error) {
	head, exists, err := resolveCheckpointCommit(ctx, root, "HEAD")
	if err != nil || !exists {
		return nil, false, err
	}
	parent := ""
	if parentRef != "" {
		parent, _, err = resolveCheckpointCommit(ctx, root, parentRef)
		if err != nil {
			return nil, false, err
		}
	}
	base := parent
	if base == "" {
		base = head
	}
	status, err := checkpointGitOutput(ctx, root, []string{"GIT_OPTIONAL_LOCKS=0"}, "status", "--porcelain=v1", "-z", "--untracked-files=normal")
	if err != nil {
		return nil, false, err
	}
	ref := checkpointRefPrefix(sessionID) + turnID
	commit := head
	if status == "" {
		treePaths, err := hardenedGitOutput(ctx, root, "ls-tree", "-r", "--name-only", "-z", head)
		if err != nil {
			return nil, false, err
		}
		if len(checkpointForbiddenPaths(treePaths)) > 0 {
			return nil, false, ErrForbiddenPath
		}
		if phase == "post" && parent != "" && parent == head {
			return unchangedCheckpointInfo(turnID, parentRef, parent, phase), false, nil
		}
	} else {
		index, err := checkpointIndexPath(ctx, root, commonDir, sessionID, true)
		if err != nil {
			return nil, false, err
		}
		env := []string{"GIT_INDEX_FILE=" + index, "GIT_OPTIONAL_LOCKS=0"}
		if _, err := checkpointGitOutput(ctx, root, env, "read-tree", base); err != nil {
			return nil, false, err
		}
		scratchStatus, err := checkpointGitOutput(ctx, root, env, "status", "--porcelain=v1", "-z", "--untracked-files=all")
		if err != nil {
			return nil, false, err
		}
		paths := checkpointChangedPaths(scratchStatus)
		for start := 0; start < len(paths); start += 200 {
			args := append([]string{"add", "-A", "--"}, literalGitPaths(paths[start:min(start+200, len(paths))])...)
			if _, err := checkpointGitOutput(ctx, root, env, args...); err != nil {
				return nil, false, err
			}
		}
		cached, err := checkpointGitOutput(ctx, root, env, "ls-files", "--cached", "-z")
		if err != nil {
			return nil, false, err
		}
		bad := checkpointForbiddenPaths(cached)
		for start := 0; start < len(bad); start += 200 {
			args := append([]string{"rm", "--cached", "--quiet", "--ignore-unmatch", "--force", "--"}, literalGitPaths(bad[start:min(start+200, len(bad))])...)
			if _, err := checkpointGitOutput(ctx, root, env, args...); err != nil {
				return nil, false, err
			}
		}
		cached, err = checkpointGitOutput(ctx, root, env, "ls-files", "--cached", "-z")
		if err != nil {
			return nil, false, err
		}
		if len(checkpointForbiddenPaths(cached)) > 0 {
			return nil, false, ErrForbiddenPath
		}
		if phase == "post" && parent != "" {
			_, stderr, code, err := runHardenedGit(ctx, root, env, true, "diff-index", "--cached", "--quiet", parent, "--")
			if err == nil && code == 0 {
				return unchangedCheckpointInfo(turnID, parentRef, parent, phase), false, nil
			}
			if code != 1 {
				return nil, false, fmt.Errorf("git checkpoint comparison: %w (%s)", err, strings.TrimSpace(stderr))
			}
		}
		tree, err := checkpointGitOutput(ctx, root, env, "write-tree")
		if err != nil {
			return nil, false, err
		}
		env = append(env, "GIT_AUTHOR_NAME=Tern", "GIT_AUTHOR_EMAIL=tern@local", "GIT_COMMITTER_NAME=Tern", "GIT_COMMITTER_EMAIL=tern@local")
		out, err := checkpointGitOutput(ctx, root, env, "commit-tree", strings.TrimSpace(tree), "-p", base, "-m", "tern checkpoint "+turnID+" "+phase, "--no-gpg-sign")
		if err != nil {
			return nil, false, err
		}
		commit = strings.TrimSpace(out)
	}
	if _, err := hardenedGitOutput(ctx, root, "-c", "core.logAllRefUpdates=false", "update-ref", "--no-deref", ref, commit); err != nil {
		return nil, false, err
	}
	if err := retainCheckpoints(ctx, root, sessionID); err != nil {
		return nil, false, err
	}
	info, err := checkpointInfo(ctx, root, turnID, ref, commit, base, phase, time.Now().UTC().Format(time.RFC3339))
	return info, err == nil, err
}

func unchangedCheckpointInfo(turnID, parentRef, parent, phase string) *CheckpointInfo {
	return &CheckpointInfo{TurnID: turnID, Ref: parentRef, Commit: parent, BaseCommit: parent, CreatedAt: time.Now().UTC().Format(time.RFC3339), Phase: phase}
}

func ListCheckpoints(ctx context.Context, cwd, sessionID string) ([]CheckpointInfo, error) {
	result := []CheckpointInfo{}
	if err := validateCheckpointIDs(sessionID, ""); err != nil {
		return result, err
	}
	ctx, cancel := checkpointContext(ctx, 15*time.Second)
	defer cancel()
	unlock, err := lockCheckpointSession(ctx, sessionID)
	if err != nil {
		return result, err
	}
	defer unlock()
	root, _, err := checkpointRepository(ctx, cwd)
	if err != nil {
		return result, err
	}
	prefix := checkpointRefPrefix(sessionID)
	out, err := hardenedGitOutput(ctx, root, "for-each-ref", "--sort=-refname", "--sort=-creatordate", "--format=%(refname)%00%(objectname)%00%(parent)%00%(creatordate:iso-strict)", prefix)
	if err != nil {
		return result, err
	}
	for _, line := range strings.Split(strings.TrimRight(out, "\r\n"), "\n") {
		if line == "" {
			continue
		}
		fields := strings.Split(strings.TrimSuffix(line, "\r"), "\x00")
		if len(fields) != 4 || !strings.HasPrefix(fields[0], prefix) {
			return result, fmt.Errorf("invalid checkpoint ref metadata")
		}
		turnID := strings.TrimPrefix(fields[0], prefix)
		if strings.HasSuffix(turnID, "_pre") {
			continue
		}
		if err := validateCheckpointIDs(sessionID, turnID); err != nil || turnID == "" {
			return result, ErrInvalidCheckpoint
		}
		base, err := checkpointBase(ctx, root, sessionID, turnID, fields[1], fields[2])
		if err != nil {
			return result, err
		}
		created, err := time.Parse(time.RFC3339, fields[3])
		if err != nil {
			return result, err
		}
		info, err := checkpointInfo(ctx, root, turnID, fields[0], fields[1], base, checkpointPhase(turnID), created.UTC().Format(time.RFC3339))
		if err != nil {
			return result, err
		}
		result = append(result, *info)
	}
	return result, nil
}

func GetCheckpointDiff(ctx context.Context, cwd, sessionID, turnID, relPath string) (*CheckpointDiffResult, error) {
	if err := validateCheckpointIDs(sessionID, turnID); err != nil || turnID == "" {
		return nil, ErrInvalidCheckpoint
	}
	ctx, cancel := checkpointContext(ctx, 15*time.Second)
	defer cancel()
	unlock, err := lockCheckpointSession(ctx, sessionID)
	if err != nil {
		return nil, err
	}
	defer unlock()
	root, _, err := checkpointRepository(ctx, cwd)
	if err != nil {
		return nil, err
	}
	commit, exists, err := resolveCheckpointCommit(ctx, root, checkpointRefPrefix(sessionID)+turnID)
	if err != nil {
		return nil, err
	}
	if !exists {
		return nil, ErrCheckpointNotFound
	}
	cleanRel := ""
	if strings.TrimSpace(relPath) != "" {
		resolved, err := SafeResolvePath(root, relPath)
		if err != nil {
			return nil, err
		}
		rel, err := filepath.Rel(root, resolved)
		if err != nil {
			return nil, err
		}
		if hasWorktreesSegment(relPath) || hasWorktreesSegment(rel) {
			return nil, ErrForbiddenPath
		}
		if rel != "." {
			cleanRel = filepath.ToSlash(rel)
		}
	}
	parents, _, err := checkpointCommitMetadata(ctx, root, commit)
	if err != nil {
		return nil, err
	}
	base, err := checkpointBase(ctx, root, sessionID, turnID, commit, parents)
	if err != nil {
		return nil, err
	}
	paths, err := checkpointSafeDiffPaths(ctx, root, base, commit, cleanRel)
	if err != nil {
		return nil, err
	}
	files, additions, deletions, err := checkpointStats(ctx, root, base, commit, paths)
	if err != nil {
		return nil, err
	}
	result := &CheckpointDiffResult{TurnID: turnID, BaseCommit: base, Commit: commit, FilesChanged: files, Additions: additions, Deletions: deletions}
	var diff strings.Builder
	for start := 0; start < len(paths); start += 200 {
		args := append([]string{"diff", "--no-ext-diff", "--no-textconv", "--no-color", "--unified=3", base, commit, "--"}, literalGitPaths(paths[start:min(start+200, len(paths))])...)
		out, err := hardenedGitOutput(ctx, root, args...)
		if err != nil {
			return nil, err
		}
		remaining := MaxCheckpointDiffBytes - diff.Len()
		if len(out) > remaining {
			end := remaining
			for end > 0 && !utf8.RuneStart(out[end]) {
				end--
			}
			diff.WriteString(out[:end])
			result.Truncated = true
			break
		}
		diff.WriteString(out)
	}
	result.Diff = diff.String()
	return result, nil
}

func RestoreCheckpoint(ctx context.Context, cwd, sessionID, turnID string) (*CheckpointRestoreResult, error) {
	if err := validateCheckpointIDs(sessionID, turnID); err != nil || turnID == "" {
		return nil, ErrInvalidCheckpoint
	}
	ctx, cancel := checkpointContext(ctx, 30*time.Second)
	defer cancel()
	unlock, err := lockCheckpointSession(ctx, sessionID)
	if err != nil {
		return nil, err
	}
	defer unlock()
	root, commonDir, err := checkpointRepository(ctx, cwd)
	if err != nil {
		return nil, err
	}
	commit, exists, err := resolveCheckpointCommit(ctx, root, checkpointRefPrefix(sessionID)+turnID)
	if err != nil {
		return nil, err
	}
	if !exists {
		return nil, ErrCheckpointNotFound
	}
	treePaths, err := hardenedGitOutput(ctx, root, "ls-tree", "-r", "--name-only", "-z", commit)
	if err != nil {
		return nil, err
	}
	if len(checkpointForbiddenPaths(treePaths)) > 0 {
		return nil, ErrForbiddenPath
	}
	undoTurnID := "pre_restore_" + strconv.FormatInt(time.Now().UTC().UnixMilli(), 10)
	undo, _, err := captureCheckpointUnlocked(ctx, root, commonDir, sessionID, undoTurnID, "", "pre_restore")
	if err != nil {
		return nil, err
	}
	if undo == nil {
		return nil, ErrCheckpointNotFound
	}
	index, err := checkpointIndexPath(ctx, root, commonDir, sessionID, true)
	if err != nil {
		return nil, err
	}
	env := []string{"GIT_INDEX_FILE=" + index, "GIT_OPTIONAL_LOCKS=0"}
	if _, err := checkpointGitOutput(ctx, root, env, "read-tree", undo.Commit); err != nil {
		return nil, err
	}
	if _, err := checkpointGitOutput(ctx, root, env, "read-tree", "--reset", "-u", commit); err != nil {
		return nil, err
	}
	return &CheckpointRestoreResult{RestoredTurnID: turnID, UndoTurnID: undoTurnID, Commit: commit}, nil
}

func CleanupSessionCheckpointIndex(ctx context.Context, cwd, sessionID string) error {
	if err := validateCheckpointIDs(sessionID, ""); err != nil {
		return err
	}
	ctx, cancel := checkpointContext(ctx, 15*time.Second)
	defer cancel()
	unlock, err := lockCheckpointSession(ctx, sessionID)
	if err != nil {
		return err
	}
	defer unlock()
	root, commonDir, err := checkpointRepository(ctx, cwd)
	if err != nil {
		return err
	}
	index, err := checkpointIndexPath(ctx, root, commonDir, sessionID, false)
	if err != nil {
		return err
	}
	var cleanupErr error
	for _, path := range []string{index, index + ".lock"} {
		if err := os.Remove(path); err != nil && !os.IsNotExist(err) {
			cleanupErr = errors.Join(cleanupErr, err)
		}
	}
	return cleanupErr
}
