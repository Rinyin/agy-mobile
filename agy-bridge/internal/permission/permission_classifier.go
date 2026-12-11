package permission

import (
	"encoding/json"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"unicode/utf8"

	"agy-bridge/internal/config"
)

// RiskLevel indicates the security risk classification for an ACP permission request.
type RiskLevel string

const (
	RiskLow  RiskLevel = "low"
	RiskHigh RiskLevel = "high"
)

// Option represents a selectable decision option returned by ACP session/request_permission.
type Option struct {
	OptionID string `json:"option_id"`
	Label    string `json:"label"`
	Kind     string `json:"kind,omitempty"`
}

// Classification contains the fail-closed risk assessment and structured fields
// extracted from an ACP session/request_permission payload.
type Classification struct {
	RiskLevel     RiskLevel `json:"risk_level"`
	Reason        string    `json:"reason,omitempty"`
	ToolName      string    `json:"tool_name"`
	ToolKind      string    `json:"tool_kind,omitempty"`
	Title         string    `json:"title"`
	Summary       string    `json:"summary"`
	CommandOrPath string    `json:"command_or_path"`
	DiffPreview   string    `json:"diff_preview,omitempty"`
	Options       []Option  `json:"options"`
}

const (
	maxDiffPreviewBytes = 16 * 1024
	maxSummaryRunes     = 240
	maxSymlinkDepth     = 40
)

var readOnlyToolAllowlist = map[string]struct{}{
	"read":              {},
	"read_file":         {},
	"view_file":         {},
	"view_file_outline": {},
	"view_code_item":    {},
	"get_file":          {},
	"open_file":         {},
	"list_dir":          {},
	"list_directory":    {},
	"ls":                {},
	"find_by_name":      {},
	"find_files":        {},
	"glob":              {},
	"glob_files":        {},
	"tree":              {},
	"grep":              {},
	"grep_search":       {},
	"ripgrep":           {},
	"search":            {},
	"search_files":      {},
	"search_code":       {},
	"codebase_search":   {},
	"find_in_files":     {},
	"git_status":        {},
	"git_diff":          {},
	"git_log":           {},
	"git_show":          {},
	"git_blame":         {},
	"git_branch":        {},
	"stat":              {},
	"file_info":         {},
	"read_only_query":   {},
}

var editToolAllowlist = map[string]struct{}{
	"edit":                       {},
	"edit_file":                  {},
	"file_edit":                  {},
	"write_file":                 {},
	"write_to_file":              {},
	"file_write":                 {},
	"create_file":                {},
	"update_file":                {},
	"save_file":                  {},
	"replace_file_content":       {},
	"multi_replace_file_content": {},
	"str_replace":                {},
	"str_replace_editor":         {},
	"patch_file":                 {},
	"apply_patch":                {},
	"apply_diff":                 {},
	"insert_text":                {},
	"notebook_edit":              {},
}

var highRiskToolTokens = map[string]struct{}{
	"shell":      {},
	"exec":       {},
	"execute":    {},
	"command":    {},
	"cmd":        {},
	"bash":       {},
	"sh":         {},
	"zsh":        {},
	"terminal":   {},
	"run":        {},
	"spawn":      {},
	"subprocess": {},
	"powershell": {},
	"system":     {},
	"eval":       {},
	"sudo":       {},
	"su":         {},
	"delete":     {},
	"remove":     {},
	"rm":         {},
	"rmdir":      {},
	"unlink":     {},
	"trash":      {},
	"purge":      {},
	"wipe":       {},
	"truncate":   {},
	"destroy":    {},
	"drop":       {},
	"chmod":      {},
	"chown":      {},
	"symlink":    {},
	"link":       {},
	"move":       {},
	"rename":     {},
	"mv":         {},
	"curl":       {},
	"wget":       {},
	"http":       {},
	"fetch":      {},
	"ssh":        {},
	"scp":        {},
	"rsync":      {},
	"docker":     {},
	"kubectl":    {},
	"install":    {},
	"uninstall":  {},
	"kill":       {},
	"push":       {},
	"reset":      {},
	"rebase":     {},
	"clean":      {},
}

var commandFieldKeys = map[string]struct{}{
	"command":       {},
	"cmd":           {},
	"command_line":  {},
	"commandline":   {},
	"script":        {},
	"shell_command": {},
	"shellcommand":  {},
	"bash":          {},
	"sh":            {},
	"argv":          {},
}

var pathRequiredReadTools = map[string]struct{}{
	"read":              {},
	"read_file":         {},
	"view_file":         {},
	"view_file_outline": {},
	"view_code_item":    {},
	"get_file":          {},
	"open_file":         {},
	"stat":              {},
	"file_info":         {},
	"list_dir":          {},
	"list_directory":    {},
	"ls":                {},
	"tree":              {},
}

var singlePathFieldKeys = map[string]struct{}{
	"path":              {},
	"file_path":         {},
	"filepath":          {},
	"file":              {},
	"filename":          {},
	"file_name":         {},
	"uri":               {},
	"file_uri":          {},
	"fileuri":           {},
	"target_file":       {},
	"targetfile":        {},
	"target_path":       {},
	"targetpath":        {},
	"target_dir":        {},
	"target_directory":  {},
	"targetdirectory":   {},
	"target":            {},
	"location":          {},
	"absolute_path":     {},
	"absolutepath":      {},
	"dest":              {},
	"destination":       {},
	"dest_path":         {},
	"src":               {},
	"source":            {},
	"source_path":       {},
	"old_path":          {},
	"new_path":          {},
	"dir":               {},
	"directory":         {},
	"dir_path":          {},
	"directory_path":    {},
	"directorypath":     {},
	"folder":            {},
	"folder_path":       {},
	"folderpath":        {},
	"root_dir":          {},
	"rootdir":           {},
	"root_path":         {},
	"rootpath":          {},
	"base_dir":          {},
	"basedir":           {},
	"base_path":         {},
	"basepath":          {},
	"parent_dir":        {},
	"parentdir":         {},
	"search_path":       {},
	"search_dir":        {},
	"searchdir":         {},
	"search_directory":  {},
	"search_root":       {},
	"searchroot":        {},
	"output_path":       {},
	"cwd":               {},
	"workdir":           {},
	"working_directory": {},
}

var multiPathFieldKeys = map[string]struct{}{
	"paths":              {},
	"files":              {},
	"file_paths":         {},
	"uris":               {},
	"file_uris":          {},
	"fileuris":           {},
	"target_files":       {},
	"targets":            {},
	"locations":          {},
	"directories":        {},
	"dirs":               {},
	"folders":            {},
	"folder_paths":       {},
	"roots":              {},
	"root_dirs":          {},
	"root_paths":         {},
	"search_paths":       {},
	"search_directories": {},
}

var sensitiveDirSegments = map[string]struct{}{
	".ssh":    {},
	".gemini": {},
	".gnupg":  {},
	".aws":    {},
	".kube":   {},
	".docker": {},
	".codex":  {},
	".claude": {},
	".cursor": {},
	".gcloud": {},
}

var safeToolNamespaces = map[string]struct{}{
	"builtin":     {},
	"fs":          {},
	"file":        {},
	"files":       {},
	"workspace":   {},
	"repo":        {},
	"git":         {},
	"search":      {},
	"code":        {},
	"ide":         {},
	"default_api": {},
	"default":     {},
	"tools":       {},
	"tool":        {},
}

var sensitiveExactNames = map[string]struct{}{
	".env":            {},
	".envrc":          {},
	".gitconfig":      {},
	".git-credentials": {},
	".gitmodules":     {},
	".netrc":          {},
	".npmrc":          {},
	".pypirc":         {},
	".pgpass":         {},
	".my.cnf":         {},
	".htpasswd":       {},
	".bash_history":   {},
	".zsh_history":    {},
	".bashrc":         {},
	".zshrc":          {},
	".profile":        {},
	".bash_profile":   {},
	"id_rsa":          {},
	"id_rsa.pub":      {},
	"id_ed25519":      {},
	"id_ed25519.pub":  {},
	"id_ecdsa":        {},
	"id_ecdsa.pub":    {},
	"id_dsa":          {},
	"authorized_keys": {},
	"known_hosts":     {},
	"ssh_config":      {},
	"sshd_config":     {},
	"passwd":          {},
	"shadow":          {},
	"sudoers":         {},
}

var sensitiveExtensions = map[string]struct{}{
	".pem":      {},
	".key":      {},
	".p12":      {},
	".pfx":      {},
	".jks":      {},
	".keystore": {},
	".kdbx":     {},
	".ovpn":     {},
	".env":      {},
}

var configOrDataExtensions = map[string]struct{}{
	"":            {},
	".json":       {},
	".yaml":       {},
	".yml":        {},
	".toml":       {},
	".ini":        {},
	".conf":       {},
	".cfg":        {},
	".txt":        {},
	".xml":        {},
	".properties": {},
	".csv":        {},
	".db":         {},
	".sqlite":     {},
	".sqlite3":    {},
}

var systemSensitivePrefixes = []string{
	"/etc",
	"/root",
	"/boot",
	"/sys",
	"/proc",
	"/dev",
	"/sbin",
	"/usr/sbin",
	"/usr/bin",
	"/bin",
	"/lib",
	"/lib64",
	"/var/run",
	"/run",
}

// ClassifyPayload parses an ACP session/request_permission JSON payload and classifies
// its security risk level using fail-closed defaults: unknown or unrecognized tools,
// shell/command execution, deletions, sensitive file targets, and paths escaping the
// resolved projectRoot all classify as RiskHigh.
func ClassifyPayload(rawPayload json.RawMessage, projectRoot string) Classification {
	if len(strings.TrimSpace(string(rawPayload))) == 0 {
		return Classification{
			RiskLevel: RiskHigh,
			Reason:    "empty permission payload (fail-closed)",
			ToolName:  "unknown",
			Title:     "Unknown Permission Request",
			Summary:   "Unknown permission request (empty payload)",
			Options:   []Option{},
		}
	}

	var rootMap map[string]any
	if err := json.Unmarshal(rawPayload, &rootMap); err != nil || rootMap == nil {
		return Classification{
			RiskLevel: RiskHigh,
			Reason:    "invalid permission payload JSON (fail-closed)",
			ToolName:  "unknown",
			Title:     "Unknown Permission Request",
			Summary:   "Unknown permission request (unparseable payload)",
			Options:   []Option{},
		}
	}
	return ClassifyMap(rootMap, projectRoot)
}

// ClassifyMap classifies a decoded ACP permission payload map against projectRoot.
func ClassifyMap(payload map[string]any, projectRoot string) Classification {
	res := Classification{
		RiskLevel: RiskHigh,
		Options:   []Option{},
	}
	if payload == nil {
		res.Reason = "nil permission payload (fail-closed)"
		res.ToolName = "unknown"
		res.Title = "Unknown Permission Request"
		res.Summary = "Unknown permission request"
		return res
	}

	toolCall := getMap(payload, "toolCall", "tool_call")
	rawInput := firstMap(
		getMap(toolCall, "rawInput", "raw_input", "input", "arguments", "args", "params"),
		getMap(payload, "rawInput", "raw_input", "input", "arguments", "args", "params"),
	)

	explicitToolName := firstNonEmpty(
		getString(toolCall, "toolName", "tool_name", "name"),
		getString(rawInput, "toolName", "tool_name"),
		getString(payload, "toolName", "tool_name", "name"),
	)
	toolKind := strings.ToLower(strings.TrimSpace(firstNonEmpty(
		getString(toolCall, "kind", "type"),
		getString(payload, "kind"),
	)))
	title := firstNonEmpty(
		getString(toolCall, "title"),
		getString(payload, "title"),
	)

	res.ToolKind = toolKind
	res.Options = extractOptions(payload)

	command := extractCommand(rawInput, payload, toolCall)
	paths, diffPreview, patchDeletes := extractPathsAndDiff(toolCall, rawInput, payload)
	res.DiffPreview = truncateBytes(diffPreview, maxDiffPreviewBytes)

	if explicitToolName != "" {
		res.ToolName = explicitToolName
	} else if toolKind != "" {
		res.ToolName = toolKind
	} else {
		res.ToolName = "unknown"
	}

	if command != "" {
		res.CommandOrPath = command
	} else if len(paths) > 0 {
		res.CommandOrPath = strings.Join(paths, ", ")
	}

	if title != "" {
		res.Title = title
	} else if res.CommandOrPath != "" {
		res.Title = fmt.Sprintf("%s: %s", res.ToolName, truncateRunes(res.CommandOrPath, 80))
	} else {
		res.Title = res.ToolName
	}

	res.Summary = buildSummary(res.Title, res.ToolName, res.CommandOrPath)

	// --- Fail-closed risk classification ---

	// 1. Any explicit shell/command payload is ALWAYS high risk.
	if command != "" {
		res.RiskLevel = RiskHigh
		res.Reason = "command or shell execution"
		return res
	}

	// 2. Patch/diff deleting a file or destructive boolean flags are ALWAYS high risk.
	if patchDeletes || hasDestructiveFlag(rawInput) || hasDestructiveFlag(payload) {
		res.RiskLevel = RiskHigh
		res.Reason = "destructive file operation"
		return res
	}

	// 3. High-risk ACP tool kinds are ALWAYS high risk.
	switch toolKind {
	case "execute", "exec", "shell", "terminal", "command", "delete", "remove", "move", "rename", "fetch", "switch_mode", "other":
		res.RiskLevel = RiskHigh
		res.Reason = fmt.Sprintf("high-risk tool kind %q", toolKind)
		return res
	}

	// 4. Inspect explicit tool name (if present) against high-risk tokens and strict allowlists.
	category := "" // "read" | "edit"
	requiresPath := false
	if explicitToolName != "" {
		normName := normalizeToolName(explicitToolName)
		if hasHighRiskToken(normName) {
			res.RiskLevel = RiskHigh
			res.Reason = fmt.Sprintf("high-risk tool %q", explicitToolName)
			return res
		}
		if _, ok := readOnlyToolAllowlist[normName]; ok {
			category = "read"
			if _, req := pathRequiredReadTools[normName]; req {
				requiresPath = true
			}
		} else if _, ok := editToolAllowlist[normName]; ok {
			category = "edit"
			requiresPath = true
		} else {
			res.RiskLevel = RiskHigh
			res.Reason = fmt.Sprintf("unrecognized tool %q (fail-closed)", explicitToolName)
			return res
		}
	} else {
		// Pure ACP toolCall without explicit toolName: only allow well-defined read/search/edit kinds,
		// and also screen the title for high-risk command/deletion indicators.
		if titleSuggestsHighRisk(title) {
			res.RiskLevel = RiskHigh
			res.Reason = "title indicates high-risk operation"
			return res
		}
		switch toolKind {
		case "read":
			category = "read"
			requiresPath = true
		case "search", "think":
			category = "read"
		case "edit":
			category = "edit"
			requiresPath = true
		default:
			res.RiskLevel = RiskHigh
			res.Reason = "unknown tool and kind (fail-closed)"
			return res
		}
	}

	// 5. Cross-check toolKind vs category for contradictions.
	if category == "read" && toolKind == "edit" {
		category = "edit"
		requiresPath = true
	}

	// 6. Validate paths strictly against resolved projectRoot and sensitive file rules.
	if requiresPath && len(paths) == 0 {
		res.RiskLevel = RiskHigh
		res.Reason = fmt.Sprintf("%s request missing target path (fail-closed)", category)
		return res
	}

	if len(paths) > 0 {
		resolvedRoot, err := resolveProjectRoot(projectRoot)
		if err != nil {
			res.RiskLevel = RiskHigh
			res.Reason = "unresolvable or missing project root whitelist (fail-closed)"
			return res
		}
		for _, p := range paths {
			if isSensitiveRawPath(p, category == "edit") {
				res.RiskLevel = RiskHigh
				res.Reason = fmt.Sprintf("sensitive target path %q", p)
				return res
			}
			resolvedTarget, inside, err := resolvePathWithinRoot(resolvedRoot, p)
			if err != nil || !inside {
				res.RiskLevel = RiskHigh
				res.Reason = fmt.Sprintf("path %q outside project whitelist", p)
				return res
			}
			if isSensitiveResolvedPath(resolvedTarget, resolvedRoot, category == "edit") {
				res.RiskLevel = RiskHigh
				res.Reason = fmt.Sprintf("sensitive resolved path %q", p)
				return res
			}
		}
	} else if category == "read" {
		// Workspace-scoped read-only tool without an explicit path (e.g., grep_search/git_status)
		// must fail closed unless confined to a valid projectRoot directory.
		if strings.TrimSpace(projectRoot) == "" {
			res.RiskLevel = RiskHigh
			res.Reason = "missing project root whitelist (fail-closed)"
			return res
		}
		if _, err := resolveProjectRoot(projectRoot); err != nil {
			res.RiskLevel = RiskHigh
			res.Reason = "invalid project root whitelist (fail-closed)"
			return res
		}
	}

	res.RiskLevel = RiskLow
	if category == "read" {
		res.Reason = "read-only tool within project whitelist"
	} else {
		res.Reason = "ordinary non-destructive edit within project whitelist"
	}
	return res
}

func resolveProjectRoot(projectRoot string) (string, error) {
	trimmed := strings.TrimSpace(projectRoot)
	if trimmed == "" {
		return "", fmt.Errorf("empty project root")
	}
	absRoot, err := filepath.Abs(filepath.Clean(trimmed))
	if err != nil {
		return "", err
	}
	realRoot, err := filepath.EvalSymlinks(absRoot)
	if err != nil {
		return "", err
	}
	info, err := os.Stat(realRoot)
	if err != nil {
		return "", err
	}
	if !info.IsDir() {
		return "", fmt.Errorf("project root is not a directory")
	}
	return filepath.Clean(realRoot), nil
}

func normalizeFileURI(raw string) (string, error) {
	p := strings.TrimSpace(raw)
	if p == "" {
		return "", fmt.Errorf("empty path")
	}
	if strings.HasPrefix(strings.ToLower(p), "file://") {
		u, err := url.Parse(p)
		if err != nil {
			return "", fmt.Errorf("invalid file URI: %w", err)
		}
		if u.Host != "" && !strings.EqualFold(u.Host, "localhost") {
			// Tolerate Windows file://C:/path where C: is parsed as host if only 2 slashes were used.
			if runtime.GOOS == "windows" && len(u.Host) == 2 && u.Host[1] == ':' {
				p = u.Host + u.Path
			} else {
				return "", fmt.Errorf("non-local file URI host %q", u.Host)
			}
		} else {
			if u.Path == "" {
				return "", fmt.Errorf("empty file URI path")
			}
			p = u.Path
			// RFC 8089 Windows file:///C:/foo -> strip leading '/' before drive letter.
			if runtime.GOOS == "windows" && len(p) >= 3 && p[0] == '/' && p[2] == ':' {
				p = p[1:]
			}
		}
		if runtime.GOOS == "windows" {
			p = filepath.FromSlash(p)
		}
	}
	if strings.ContainsRune(p, 0) {
		return "", fmt.Errorf("path contains NUL byte")
	}
	return p, nil
}

func isPermLinkOrJunction(m os.FileMode) bool {
	return m&os.ModeSymlink != 0 || (runtime.GOOS == "windows" && m&os.ModeIrregular != 0)
}

func permPathsEqual(a, b string) bool {
	ca := filepath.Clean(a)
	cb := filepath.Clean(b)
	if runtime.GOOS == "windows" {
		return strings.EqualFold(ca, cb)
	}
	return ca == cb
}

// resolvePathWithinRoot resolves targetPath (relative to resolvedRoot or absolute)
// while following symlinks and Windows junctions safely (including non-existent leaf targets and dangling symlinks).
// Returns (resolvedAbsPath, isStrictlyInsideRoot, err).
func resolvePathWithinRoot(resolvedRoot, targetPath string) (string, bool, error) {
	p, err := normalizeFileURI(targetPath)
	if err != nil {
		return "", false, err
	}

	// Expand leading ~ explicitly so ~/.gemini or ~/.ssh never masquerades as a relative path.
	if p == "~" || strings.HasPrefix(p, "~/") || strings.HasPrefix(p, `~\`) {
		home, err := os.UserHomeDir()
		if err != nil || home == "" {
			return "", false, fmt.Errorf("cannot resolve home directory")
		}
		if p == "~" {
			p = home
		} else {
			p = filepath.Join(home, p[2:])
		}
	}

	if filepath.IsAbs(p) {
		start := string(filepath.Separator)
		rest := filepath.ToSlash(p)
		if vol := filepath.VolumeName(p); vol != "" {
			start = vol + string(filepath.Separator)
			rest = filepath.ToSlash(strings.TrimPrefix(p, vol))
		}
		resolved, err := resolveSegmentsAllowNonExistent(start, strings.Split(rest, "/"))
		if err != nil {
			return "", false, err
		}
		return resolved, isWithinDir(resolvedRoot, resolved), nil
	}

	// On Windows, paths starting with '/' or '\' (e.g. "/etc/hosts", "\Windows\System32", "\\server\share")
	// or drive-relative paths ("C:foo") have filepath.IsAbs == false; never treat them as relative to projectRoot!
	if strings.HasPrefix(p, "/") || strings.HasPrefix(p, `\`) || filepath.VolumeName(p) != "" ||
		(len(p) >= 2 && ((p[0] >= 'A' && p[0] <= 'Z') || (p[0] >= 'a' && p[0] <= 'z')) && p[1] == ':') {
		return "", false, nil
	}

	// Walk raw relative segments WITHOUT pre-cleaning '..' so a symlink-to-outside
	// followed by '..' cannot be masked by lexical cleaning.
	rawSegs := strings.Split(strings.ReplaceAll(p, `\`, "/"), "/")
	cur := resolvedRoot
	hops := 0
	for _, seg := range rawSegs {
		if seg == "" || seg == "." {
			continue
		}
		if seg == ".." {
			if permPathsEqual(cur, resolvedRoot) {
				return "", false, nil
			}
			cur = filepath.Dir(cur)
			if !isWithinDir(resolvedRoot, cur) {
				return "", false, nil
			}
			continue
		}
		next := filepath.Join(cur, seg)
		fi, err := os.Lstat(next)
		if err != nil {
			if os.IsNotExist(err) {
				cur = next
				continue
			}
			return "", false, err
		}
		if isPermLinkOrJunction(fi.Mode()) {
			hops++
			if hops > maxSymlinkDepth {
				return "", false, fmt.Errorf("too many symlinks")
			}
			resolvedTarget, err := evalSymlinksAllowNonExistent(next)
			if err != nil {
				return "", false, err
			}
			if !isWithinDir(resolvedRoot, resolvedTarget) {
				return resolvedTarget, false, nil
			}
			cur = resolvedTarget
			continue
		}
		cur = next
	}

	resolved, err := evalSymlinksAllowNonExistent(cur)
	if err != nil {
		return "", false, err
	}
	return resolved, isWithinDir(resolvedRoot, resolved), nil
}

func resolveSegmentsAllowNonExistent(start string, segs []string) (string, error) {
	cur := filepath.Clean(start)
	hops := 0
	for _, seg := range segs {
		if seg == "" || seg == "." {
			continue
		}
		if seg == ".." {
			cur = filepath.Dir(cur)
			continue
		}
		next := filepath.Join(cur, seg)
		fi, err := os.Lstat(next)
		if err != nil {
			if os.IsNotExist(err) {
				cur = next
				continue
			}
			return "", err
		}
		if isPermLinkOrJunction(fi.Mode()) {
			hops++
			if hops > maxSymlinkDepth {
				return "", fmt.Errorf("too many symlinks")
			}
			resolvedTarget, err := evalSymlinksAllowNonExistent(next)
			if err != nil {
				return "", err
			}
			cur = resolvedTarget
			continue
		}
		cur = next
	}
	return evalSymlinksAllowNonExistent(cur)
}

// evalSymlinksAllowNonExistent resolves symlinks and Windows junctions along path, supporting non-existent leaf
// files (for new file creation) while still resolving any existing ancestor or dangling symlink.
func evalSymlinksAllowNonExistent(absPath string) (string, error) {
	cur := filepath.Clean(absPath)

	// Walk up until we find an existing path (using Lstat so dangling symlinks & Windows junctions are detected!).
	var tail []string
	hops := 0
	for {
		fi, err := os.Lstat(cur)
		if err == nil {
			if isPermLinkOrJunction(fi.Mode()) {
				hops++
				if hops > maxSymlinkDepth {
					return "", fmt.Errorf("too many symlinks")
				}
				linkTarget, rerr := os.Readlink(cur)
				if rerr != nil {
					return "", rerr
				}
				if !filepath.IsAbs(linkTarget) {
					linkTarget = filepath.Join(filepath.Dir(cur), linkTarget)
				}
				// Re-attach remaining tail components and resolve from the link target.
				rebuilt := linkTarget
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

func isWithinDir(root, target string) bool {
	root = filepath.Clean(root)
	target = filepath.Clean(target)
	if runtime.GOOS == "windows" {
		if !strings.EqualFold(filepath.VolumeName(root), filepath.VolumeName(target)) {
			return false
		}
		rLow := strings.ToLower(root)
		tLow := strings.ToLower(target)
		if tLow == rLow {
			return true
		}
		prefix := rLow
		if !strings.HasSuffix(prefix, string(filepath.Separator)) {
			prefix += string(filepath.Separator)
		}
		return strings.HasPrefix(tLow, prefix)
	}
	if target == root {
		return true
	}
	prefix := root
	if !strings.HasSuffix(prefix, string(filepath.Separator)) {
		prefix += string(filepath.Separator)
	}
	return strings.HasPrefix(target, prefix)
}

func isSensitiveRawPath(rawPath string, isWrite bool) bool {
	p, err := normalizeFileURI(rawPath)
	if err != nil {
		return true
	}
	slashPath := strings.ReplaceAll(p, `\`, "/")
	lower := strings.ToLower(slashPath)

	// Explicit home-relative sensitive directories even before expansion.
	if config.HasGeminiSegment(slashPath) ||
		strings.HasPrefix(lower, "~/.ssh") || strings.HasPrefix(lower, "%userprofile%/.ssh") ||
		strings.Contains(lower, "/.ssh/") || strings.HasSuffix(lower, "/.ssh") || lower == ".ssh" {
		return true
	}
	return checkPathSegmentsAndName(slashPath, isWrite)
}

func isSensitiveResolvedPath(resolvedTarget, resolvedRoot string, isWrite bool) bool {
	slashAbs := filepath.ToSlash(filepath.Clean(resolvedTarget))
	lowerAbs := strings.ToLower(slashAbs)

	for _, prefix := range systemSensitivePrefixes {
		if lowerAbs == prefix || strings.HasPrefix(lowerAbs, prefix+"/") {
			return true
		}
	}

	// Check both full path (for .gemini/.ssh/.config/systemd/etc.) and relative path inside project.
	if checkPathSegmentsAndName(slashAbs, isWrite) {
		return true
	}
	if rel, err := filepath.Rel(resolvedRoot, resolvedTarget); err == nil {
		if checkPathSegmentsAndName(filepath.ToSlash(rel), isWrite) {
			return true
		}
	}
	return false
}

func normalizeSensitiveSegment(seg string) string {
	return strings.ToLower(config.StripWindowsADSAndTrailing(seg))
}

func checkPathSegmentsAndName(slashPath string, isWrite bool) bool {
	normalizedSlash := strings.ReplaceAll(slashPath, `\`, "/")
	parts := strings.Split(normalizedSlash, "/")
	rawBase := ""
	for i, seg := range parts {
		if seg != "" && seg != "." {
			rawBase = seg
		}
		lseg := normalizeSensitiveSegment(seg)
		if lseg == "" || lseg == "." {
			continue
		}
		if _, ok := sensitiveDirSegments[lseg]; ok {
			return true
		}
		// Any write inside .git/ (hooks, config, HEAD, etc.) is high risk;
		// reading .git/config, .git/hooks/*, .git/credentials is also high risk.
		if lseg == ".git" {
			if isWrite {
				return true
			}
			if i+1 < len(parts) {
				next := normalizeSensitiveSegment(parts[i+1])
				if next == "config" || next == "hooks" || strings.Contains(next, "credential") {
					return true
				}
			}
		}
		// ~/.config/agy-bridge, ~/.config/systemd, ~/.config/gcloud, ~/.config/gh
		if lseg == ".config" && i+1 < len(parts) {
			next := normalizeSensitiveSegment(parts[i+1])
			switch next {
			case "agy-bridge", "systemd", "gcloud", "gh", "git":
				return true
			}
		}
		// Directory explicitly named secrets or credentials (non-leaf)
		if i < len(parts)-1 && (lseg == "secrets" || lseg == "credentials") {
			return true
		}
	}

	base := normalizeSensitiveSegment(rawBase)
	if base == "" || base == "." || base == "/" {
		return false
	}
	if _, ok := sensitiveExactNames[base]; ok {
		return true
	}
	// .env.* (e.g. .env.local, .env.production) or *.env
	if strings.HasPrefix(base, ".env.") || strings.HasSuffix(base, ".env") {
		return true
	}

	ext := strings.ToLower(filepath.Ext(base))
	if _, ok := sensitiveExtensions[ext]; ok {
		return true
	}

	// Secret/credential config/data files (avoiding false positives on ordinary .go/.ts/.kt source files).
	if _, isConfigOrData := configOrDataExtensions[ext]; isConfigOrData {
		stem := strings.TrimSuffix(base, ext)
		if stem == "secret" || stem == "secrets" ||
			stem == "credential" || stem == "credentials" ||
			stem == "token" || stem == "tokens" ||
			strings.Contains(stem, "secret") ||
			strings.Contains(stem, "credential") ||
			strings.Contains(stem, "service_account") ||
			strings.Contains(stem, "service-account") ||
			strings.Contains(stem, "private_key") ||
			strings.Contains(stem, "private-key") ||
			strings.Contains(stem, "api_key") ||
			strings.Contains(stem, "apikey") {
			return true
		}
	}
	return false
}

func normalizeToolName(name string) string {
	s := strings.TrimSpace(name)
	// Only strip namespace prefixes (e.g. "builtin:read_file", "fs/read_file") when every
	// prefix segment belongs to safeToolNamespaces; otherwise retain the full flattened name
	// so names like "shell_exec:read_file" or untrusted prefixes cannot downgrade to allowlisted tools.
	if idx := strings.LastIndexAny(s, ":/"); idx >= 0 {
		prefix := s[:idx]
		allSafe := prefix != ""
		if allSafe {
			for _, part := range strings.FieldsFunc(prefix, func(r rune) bool { return r == ':' || r == '/' }) {
				np := normalizeSnakeIdent(part)
				if _, ok := safeToolNamespaces[np]; !ok || hasHighRiskToken(np) {
					allSafe = false
					break
				}
			}
		}
		if allSafe {
			s = s[idx+1:]
		}
	}
	return normalizeSnakeIdent(s)
}

func normalizeSnakeIdent(s string) string {
	// Convert camelCase to snake_case before lowercasing.
	var b strings.Builder
	b.Grow(len(s) + 4)
	for i, r := range s {
		if r == '-' || r == '.' || r == ' ' || r == ':' || r == '/' {
			b.WriteByte('_')
			continue
		}
		if r >= 'A' && r <= 'Z' {
			if i > 0 {
				prev := s[i-1]
				if prev >= 'a' && prev <= 'z' || (prev >= '0' && prev <= '9') {
					b.WriteByte('_')
				}
			}
			b.WriteByte(byte(r + ('a' - 'A')))
		} else {
			b.WriteRune(r)
		}
	}
	res := strings.Trim(b.String(), "_")
	for strings.Contains(res, "__") {
		res = strings.ReplaceAll(res, "__", "_")
	}
	return res
}

func hasHighRiskToken(normName string) bool {
	if normName == "" {
		return true
	}
	for _, tok := range strings.Split(normName, "_") {
		if _, ok := highRiskToolTokens[tok]; ok {
			return true
		}
	}
	return false
}

func titleSuggestsHighRisk(title string) bool {
	if strings.TrimSpace(title) == "" {
		return false
	}
	lower := strings.ToLower(title)
	// Tokenize on non-alphanumeric separators so we check whole words (e.g. "run", "delete", "rm", "shell").
	words := strings.FieldsFunc(lower, func(r rune) bool {
		return !((r >= 'a' && r <= 'z') || (r >= '0' && r <= '9'))
	})
	for _, w := range words {
		switch w {
		case "delete", "remove", "rm", "rmdir", "unlink", "shell", "bash", "powershell", "pwsh", "terminal", "execute", "exec", "command", "run", "spawn", "curl", "wget", "drop", "wipe", "truncate", "kill", "push", "reset", "rebase", "sudo", "chmod", "chown":
			return true
		}
	}
	return false
}

func hasDestructiveFlag(m map[string]any) bool {
	return hasDestructiveFlagDepth(m, 0)
}

func hasDestructiveFlagDepth(m map[string]any, depth int) bool {
	if m == nil || depth > 4 {
		return false
	}
	for k, v := range m {
		nk := normalizeToolName(k)
		if nk == "delete" || nk == "remove" || nk == "force_delete" || nk == "truncate" {
			if b, ok := v.(bool); ok && b {
				return true
			}
		}
		switch nested := v.(type) {
		case map[string]any:
			if hasDestructiveFlagDepth(nested, depth+1) {
				return true
			}
		case []any:
			for _, item := range nested {
				if sub, ok := item.(map[string]any); ok && hasDestructiveFlagDepth(sub, depth+1) {
					return true
				}
			}
		}
	}
	return false
}

func extractCommand(maps ...map[string]any) string {
	for _, m := range maps {
		if m == nil {
			continue
		}
		for k, v := range m {
			nk := normalizeToolName(k)
			if _, ok := commandFieldKeys[nk]; !ok {
				continue
			}
			switch tv := v.(type) {
			case string:
				if s := strings.TrimSpace(tv); s != "" {
					return s
				}
			case []any:
				parts := make([]string, 0, len(tv))
				for _, item := range tv {
					if s, ok := item.(string); ok && strings.TrimSpace(s) != "" {
						parts = append(parts, s)
					}
				}
				if len(parts) > 0 {
					return strings.Join(parts, " ")
				}
			}
		}
	}
	return ""
}

func extractPathsAndDiff(toolCall, rawInput, payload map[string]any) ([]string, string, bool) {
	seen := make(map[string]struct{})
	var paths []string
	addPath := func(p string) {
		p = strings.TrimSpace(p)
		if p == "" {
			return
		}
		if _, ok := seen[p]; !ok {
			seen[p] = struct{}{}
			paths = append(paths, p)
		}
	}

	var diffParts []string
	patchDeletes := false

	// 1. toolCall.locations[]
	if toolCall != nil {
		if locs, ok := getSlice(toolCall, "locations"); ok {
			for _, item := range locs {
				if lm, ok := item.(map[string]any); ok {
					if p := firstNonEmpty(getString(lm, "path"), getString(lm, "uri")); p != "" {
						addPath(p)
					}
				}
			}
		}
		// 2. toolCall.content[] (ACP diff items)
		if contents, ok := getSlice(toolCall, "content"); ok {
			for _, item := range contents {
				cm, ok := item.(map[string]any)
				if !ok {
					continue
				}
				if p := getString(cm, "path", "file_path", "filePath"); p != "" {
					addPath(p)
				}
				if strings.EqualFold(getString(cm, "type"), "diff") {
					oldText, hasOld := getStringOK(cm, "oldText", "old_text")
					newText, hasNew := getStringOK(cm, "newText", "new_text")
					if hasOld || hasNew {
						p := getString(cm, "path", "file_path", "filePath")
						diffParts = append(diffParts, formatSimpleDiff(p, oldText, newText))
					}
				}
			}
		}
	}

	// 3. Extract paths and diff previews from toolCall, rawInput, and top-level payload.
	for _, m := range []map[string]any{toolCall, rawInput, payload} {
		if m == nil {
			continue
		}
		for k, v := range m {
			nk := normalizeToolName(k)
			if _, ok := singlePathFieldKeys[nk]; ok {
				if s, ok := v.(string); ok {
					addPath(s)
				}
			}
			if _, ok := multiPathFieldKeys[nk]; ok {
				if sl, ok := v.([]any); ok {
					for _, item := range sl {
						if s, ok := item.(string); ok {
							addPath(s)
						}
					}
				}
			}
			// Nested arrays of edits/changes/patches
			if nk == "edits" || nk == "changes" || nk == "patches" || nk == "files" {
				if sl, ok := v.([]any); ok {
					for _, item := range sl {
						if em, ok := item.(map[string]any); ok {
							for ek, ev := range em {
								if _, ok := singlePathFieldKeys[normalizeToolName(ek)]; ok {
									if s, ok := ev.(string); ok {
										addPath(s)
									}
								}
							}
						}
					}
				}
			}
			// Direct diff/patch text
			if nk == "diff" || nk == "patch" || nk == "diff_preview" || nk == "unified_diff" {
				if s, ok := v.(string); ok && strings.TrimSpace(s) != "" {
					diffParts = append(diffParts, s)
					pPaths, del := parsePatchHeaders(s)
					for _, pp := range pPaths {
						addPath(pp)
					}
					if del {
						patchDeletes = true
					}
				}
			}
		}

		// Build diff preview from old/new replacement fields if no explicit diff yet.
		if len(diffParts) == 0 {
			oldText, hasOld := getStringOK(m, "oldText", "old_text", "old_string", "oldString", "targetContent", "target_content", "TargetContent")
			newText, hasNew := getStringOK(m, "newText", "new_text", "new_string", "newString", "replacementContent", "replacement_content", "ReplacementContent")
			if hasOld || hasNew {
				p := ""
				if len(paths) > 0 {
					p = paths[0]
				}
				diffParts = append(diffParts, formatSimpleDiff(p, oldText, newText))
			}
		}
	}

	return paths, strings.Join(diffParts, "\n"), patchDeletes
}

func parsePatchHeaders(patch string) ([]string, bool) {
	var paths []string
	destructive := false
	for _, line := range strings.Split(patch, "\n") {
		trimmed := strings.TrimSpace(line)
		switch {
		case hasPrefixFold(trimmed, "*** Delete File:"):
			destructive = true
			p := strings.TrimSpace(trimmed[len("*** Delete File:"):])
			if p != "" {
				paths = append(paths, p)
			}
		case hasPrefixFold(trimmed, "*** Move to:"):
			destructive = true
			p := strings.TrimSpace(trimmed[len("*** Move to:"):])
			if p != "" {
				paths = append(paths, p)
			}
		case hasPrefixFold(trimmed, "*** Update File:"):
			p := strings.TrimSpace(trimmed[len("*** Update File:"):])
			if p != "" {
				paths = append(paths, p)
			}
		case hasPrefixFold(trimmed, "*** Add File:"):
			p := strings.TrimSpace(trimmed[len("*** Add File:"):])
			if p != "" {
				paths = append(paths, p)
			}
		case strings.HasPrefix(trimmed, "rename from "):
			destructive = true
			p := strings.TrimSpace(strings.TrimPrefix(trimmed, "rename from "))
			if p != "" {
				paths = append(paths, p)
			}
		case strings.HasPrefix(trimmed, "rename to "):
			destructive = true
			p := strings.TrimSpace(strings.TrimPrefix(trimmed, "rename to "))
			if p != "" {
				paths = append(paths, p)
			}
		case strings.HasPrefix(trimmed, "+++ "):
			p := strings.TrimSpace(strings.TrimPrefix(trimmed, "+++ "))
			if idx := strings.IndexByte(p, '\t'); idx >= 0 {
				p = p[:idx]
			}
			if p == "/dev/null" {
				destructive = true
			} else {
				p = strings.TrimPrefix(p, "b/")
				if p != "" {
					paths = append(paths, p)
				}
			}
		case strings.HasPrefix(trimmed, "--- "):
			p := strings.TrimSpace(strings.TrimPrefix(trimmed, "--- "))
			if idx := strings.IndexByte(p, '\t'); idx >= 0 {
				p = p[:idx]
			}
			if p != "/dev/null" {
				p = strings.TrimPrefix(p, "a/")
				if p != "" {
					paths = append(paths, p)
				}
			}
		}
	}
	return paths, destructive
}

func hasPrefixFold(s, prefix string) bool {
	return len(s) >= len(prefix) && strings.EqualFold(s[:len(prefix)], prefix)
}

func formatSimpleDiff(path, oldText, newText string) string {
	var b strings.Builder
	if path != "" {
		b.WriteString("--- a/")
		b.WriteString(path)
		b.WriteString("\n+++ b/")
		b.WriteString(path)
		b.WriteString("\n")
	}
	if oldText != "" {
		for _, line := range strings.Split(oldText, "\n") {
			b.WriteString("-")
			b.WriteString(line)
			b.WriteString("\n")
		}
	}
	if newText != "" {
		for _, line := range strings.Split(newText, "\n") {
			b.WriteString("+")
			b.WriteString(line)
			b.WriteString("\n")
		}
	}
	return strings.TrimRight(b.String(), "\n")
}

func extractOptions(payload map[string]any) []Option {
	rawOpts, ok := getSlice(payload, "options")
	if !ok || len(rawOpts) == 0 {
		return []Option{}
	}
	opts := make([]Option, 0, len(rawOpts))
	for _, item := range rawOpts {
		om, ok := item.(map[string]any)
		if !ok {
			continue
		}
		id := firstNonEmpty(
			getString(om, "optionId", "option_id", "id"),
		)
		if id == "" {
			continue
		}
		label := firstNonEmpty(
			getString(om, "name", "label", "title"),
			id,
		)
		kind := getString(om, "kind")
		opts = append(opts, Option{
			OptionID: id,
			Label:    label,
			Kind:     kind,
		})
	}
	return opts
}

func buildSummary(title, toolName, cmdOrPath string) string {
	var s string
	switch {
	case title != "" && cmdOrPath != "" && !strings.Contains(title, cmdOrPath):
		s = fmt.Sprintf("%s (%s)", title, cmdOrPath)
	case title != "":
		s = title
	case cmdOrPath != "":
		s = fmt.Sprintf("%s: %s", toolName, cmdOrPath)
	default:
		s = toolName
	}
	return truncateRunes(s, maxSummaryRunes)
}

func truncateRunes(s string, max int) string {
	if max <= 0 {
		return ""
	}
	runes := []rune(s)
	if len(runes) <= max {
		return s
	}
	if max <= 3 {
		return string(runes[:max])
	}
	return string(runes[:max-3]) + "..."
}

func truncateBytes(s string, max int) string {
	if max <= 0 {
		return ""
	}
	if len(s) <= max {
		return s
	}
	const suffix = "\n... (truncated)"
	cut := max - len(suffix)
	if cut < 0 {
		cut = max
		for cut > 0 && !utf8.RuneStart(s[cut]) {
			cut--
		}
		return s[:cut]
	}
	for cut > 0 && !utf8.RuneStart(s[cut]) {
		cut--
	}
	return s[:cut] + suffix
}

func getMap(m map[string]any, keys ...string) map[string]any {
	if m == nil {
		return nil
	}
	for _, k := range keys {
		if v, ok := m[k]; ok {
			if sub, ok := v.(map[string]any); ok {
				return sub
			}
		}
	}
	return nil
}

func firstMap(maps ...map[string]any) map[string]any {
	for _, m := range maps {
		if m != nil {
			return m
		}
	}
	return nil
}

func getSlice(m map[string]any, keys ...string) ([]any, bool) {
	if m == nil {
		return nil, false
	}
	for _, k := range keys {
		if v, ok := m[k]; ok {
			if sl, ok := v.([]any); ok {
				return sl, true
			}
		}
	}
	return nil, false
}

func getString(m map[string]any, keys ...string) string {
	s, _ := getStringOK(m, keys...)
	return s
}

func getStringOK(m map[string]any, keys ...string) (string, bool) {
	if m == nil {
		return "", false
	}
	for _, k := range keys {
		if v, ok := m[k]; ok {
			if s, ok := v.(string); ok {
				return s, true
			}
		}
	}
	return "", false
}

func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if trimmed := strings.TrimSpace(v); trimmed != "" {
			return trimmed
		}
	}
	return ""
}
