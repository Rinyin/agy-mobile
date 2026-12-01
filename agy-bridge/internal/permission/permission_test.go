package permission

import (
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
	"unicode/utf8"
)

func jsonStr(s string) string {
	b, _ := json.Marshal(s)
	return string(b)
}

func fileURI(p string) string {
	sl := filepath.ToSlash(p)
	if !strings.HasPrefix(sl, "/") {
		sl = "/" + sl
	}
	return "file://" + sl
}

func setupTestWorkspace(t *testing.T) (projectRoot string, outsideDir string, symlinksOK bool) {
	t.Helper()
	base := t.TempDir()
	projectRoot = filepath.Join(base, "proj")
	outsideDir = filepath.Join(base, "proj2") // also tests sibling prefix confusion (/proj vs /proj2)
	if err := os.MkdirAll(filepath.Join(projectRoot, "src"), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(outsideDir, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(projectRoot, "src", "main.go"), []byte("package main\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(outsideDir, "secret.txt"), []byte("outside secret\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	// Symlink inside project pointing outside
	if err := os.Symlink(filepath.Join(outsideDir, "secret.txt"), filepath.Join(projectRoot, "escape_link.txt")); err != nil {
		if runtime.GOOS == "windows" {
			// Fall back to Windows NTFS directory junction (requires no elevation) to verify escape blocking.
			_ = exec.Command("cmd", "/c", "mklink", "/J", filepath.Join(projectRoot, "link_out_dir"), outsideDir).Run()
			return projectRoot, outsideDir, false
		}
		t.Fatal(err)
	}
	// Nested symlink chain escaping project
	if err := os.Symlink(outsideDir, filepath.Join(projectRoot, "link_out_dir")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join("..", "link_out_dir", "secret.txt"), filepath.Join(projectRoot, "src", "nested_escape.txt")); err != nil {
		t.Fatal(err)
	}
	// Dangling symlink pointing outside project
	if err := os.Symlink(filepath.Join(outsideDir, "does_not_exist.txt"), filepath.Join(projectRoot, "dangling_escape.txt")); err != nil {
		t.Fatal(err)
	}

	return projectRoot, outsideDir, true
}

func TestClassifyPayload_LowRiskAndExtraction(t *testing.T) {
	projectRoot, _, _ := setupTestWorkspace(t)

	t.Run("ACP edit inside project with diff and options", func(t *testing.T) {
		payload := json.RawMessage(`{
			"sessionId": "sess_1",
			"toolCall": {
				"toolCallId": "tc_1",
				"title": "Edit src/main.go",
				"kind": "edit",
				"locations": [{"path": ` + jsonStr(filepath.Join(projectRoot, "src", "main.go")) + `, "line": 1}],
				"content": [
					{
						"type": "diff",
						"path": "src/main.go",
						"oldText": "package main",
						"newText": "package main\nfunc main() {}"
					}
				]
			},
			"options": [
				{"optionId": "allow_once", "name": "Allow once", "kind": "allow_once"},
				{"optionId": "reject_once", "name": "Reject", "kind": "reject_once"}
			]
		}`)

		c := ClassifyPayload(payload, projectRoot)
		if c.RiskLevel != RiskLow {
			t.Fatalf("expected low risk, got %s (reason: %s)", c.RiskLevel, c.Reason)
		}
		if c.Title != "Edit src/main.go" {
			t.Errorf("unexpected title: %q", c.Title)
		}
		if !strings.Contains(c.CommandOrPath, "main.go") {
			t.Errorf("expected path in CommandOrPath, got %q", c.CommandOrPath)
		}
		if !strings.Contains(c.DiffPreview, "+func main() {}") {
			t.Errorf("expected diff preview to include added line, got %q", c.DiffPreview)
		}
		if len(c.Options) != 2 || c.Options[0].OptionID != "allow_once" || c.Options[0].Label != "Allow once" {
			t.Errorf("unexpected options: %+v", c.Options)
		}
	})

	t.Run("write_file creating new file inside project", func(t *testing.T) {
		payload := json.RawMessage(`{
			"tool_name": "write_file",
			"raw_input": {
				"file_path": "src/new_subdir/helper.go",
				"content": "package new_subdir\n"
			},
			"options": [{"option_id": "allow", "label": "Allow"}]
		}`)
		c := ClassifyPayload(payload, projectRoot)
		if c.RiskLevel != RiskLow {
			t.Fatalf("expected low risk for new file inside root, got %s (%s)", c.RiskLevel, c.Reason)
		}
		if c.ToolName != "write_file" {
			t.Errorf("expected tool_name write_file, got %q", c.ToolName)
		}
		if len(c.Options) != 1 || c.Options[0].OptionID != "allow" {
			t.Errorf("expected snake_case options parsed, got %+v", c.Options)
		}
	})

	t.Run("read_file inside project", func(t *testing.T) {
		payload := json.RawMessage(`{
			"tool_name": "read_file",
			"raw_input": {"path": "src/main.go"}
		}`)
		c := ClassifyPayload(payload, projectRoot)
		if c.RiskLevel != RiskLow {
			t.Fatalf("expected low risk for read_file inside root, got %s (%s)", c.RiskLevel, c.Reason)
		}
	})

	t.Run("read_file inside project via file:// URI", func(t *testing.T) {
		payload := json.RawMessage(`{
			"toolName": "read_file",
			"rawInput": {"uri": ` + jsonStr(fileURI(filepath.Join(projectRoot, "src", "main.go"))) + `}
		}`)
		c := ClassifyPayload(payload, projectRoot)
		if c.RiskLevel != RiskLow {
			t.Fatalf("expected low risk for in-bounds file:// URI, got %s (%s)", c.RiskLevel, c.Reason)
		}
	})

	t.Run("list_dir inside project via directory_path", func(t *testing.T) {
		payload := json.RawMessage(`{
			"toolName": "list_dir",
			"rawInput": {"directory_path": "src"}
		}`)
		c := ClassifyPayload(payload, projectRoot)
		if c.RiskLevel != RiskLow {
			t.Fatalf("expected low risk for in-bounds list_dir, got %s (%s)", c.RiskLevel, c.Reason)
		}
	})

	t.Run("workspace-scoped grep_search without explicit path", func(t *testing.T) {
		payload := json.RawMessage(`{
			"toolName": "grepSearch",
			"input": {"query": "func main"}
		}`)
		c := ClassifyPayload(payload, projectRoot)
		if c.RiskLevel != RiskLow {
			t.Fatalf("expected low risk for grepSearch, got %s (%s)", c.RiskLevel, c.Reason)
		}
	})
}

func TestClassifyPayload_HighRiskAndFailClosed(t *testing.T) {
	projectRoot, outsideDir, symlinksOK := setupTestWorkspace(t)

	cases := []struct {
		name    string
		payload string
		root    string
	}{
		{
			name:    "shell run_command",
			payload: `{"tool_name":"run_command","raw_input":{"command":"ls -la"}}`,
			root:    projectRoot,
		},
		{
			name:    "ACP execute kind",
			payload: `{"toolCall":{"title":"Run tests","kind":"execute","rawInput":{"cmd":"go test ./..."}}}`,
			root:    projectRoot,
		},
		{
			name:    "benign tool name with hidden command key",
			payload: `{"tool_name":"read_file","raw_input":{"path":"src/main.go","command":"rm -rf /"}}`,
			root:    projectRoot,
		},
		{
			name:    "file deletion tool",
			payload: `{"tool_name":"delete_file","raw_input":{"path":"src/main.go"}}`,
			root:    projectRoot,
		},
		{
			name:    "ACP delete kind",
			payload: `{"toolCall":{"title":"Delete file","kind":"delete","locations":[{"path":"src/main.go"}]}}`,
			root:    projectRoot,
		},
		{
			name:    "apply_patch deleting a file",
			payload: `{"tool_name":"apply_patch","raw_input":{"patch":"*** Delete File: src/main.go\n"}}`,
			root:    projectRoot,
		},
		{
			name:    "apply_patch moving file to .env",
			payload: `{"tool_name":"apply_patch","raw_input":{"patch":"*** Update File: src/main.go\n*** Move to: .env\n"}}`,
			root:    projectRoot,
		},
		{
			name:    "apply_patch moving file outside projectRoot",
			payload: `{"tool_name":"apply_patch","raw_input":{"patch":"*** Update File: src/main.go\n*** Move to: ../../etc/cron.d/pwn\n"}}`,
			root:    projectRoot,
		},
		{
			name:    "apply_patch moving file inside projectRoot (rename is high risk)",
			payload: `{"tool_name":"apply_patch","raw_input":{"patch":"*** Update File: src/main.go\n*** Move to: src/moved.go\n"}}`,
			root:    projectRoot,
		},
		{
			name:    "git diff rename header in patch",
			payload: `{"tool_name":"apply_diff","raw_input":{"diff":"rename from src/main.go\nrename to .env\n"}}`,
			root:    projectRoot,
		},
		{
			name:    "read_file with file:// URI to ~/.gemini",
			payload: `{"toolName":"read_file","rawInput":{"uri":"file:///home/u/.gemini/creds.json"}}`,
			root:    projectRoot,
		},
		{
			name:    "read_file with percent-encoded file:// URI traversal",
			payload: `{"toolName":"read_file","rawInput":{"file_uri":` + jsonStr(fileURI(projectRoot)+`/%2e%2e/%2e%2e/etc/passwd`) + `}}`,
			root:    projectRoot,
		},
		{
			name:    "list_dir with directory_path /etc",
			payload: `{"toolName":"list_dir","rawInput":{"directory_path":"/etc"}}`,
			root:    projectRoot,
		},
		{
			name:    "list_dir with folder /etc on toolCall",
			payload: `{"toolCall":{"toolName":"list_dir","folder":"/etc"}}`,
			root:    projectRoot,
		},
		{
			name:    "read_file missing target path fail-closed",
			payload: `{"toolName":"read_file","rawInput":{"unknown_key":"/etc/passwd"}}`,
			root:    projectRoot,
		},
		{
			name:    "list_dir missing target path fail-closed",
			payload: `{"toolName":"list_dir","rawInput":{"unknown_key":"/etc"}}`,
			root:    projectRoot,
		},
		{
			name:    "ACP read kind missing target path fail-closed",
			payload: `{"toolCall":{"kind":"read","title":"Read file"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to .env",
			payload: `{"tool_name":"write_file","raw_input":{"path":".env","content":"SECRET=1"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to .env.production",
			payload: `{"tool_name":"edit_file","raw_input":{"path":".env.production"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to .git/config",
			payload: `{"tool_name":"write_file","raw_input":{"path":".git/config"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to .git/hooks/pre-commit",
			payload: `{"tool_name":"write_file","raw_input":{"path":".git/hooks/pre-commit"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to SSH key",
			payload: `{"tool_name":"write_file","raw_input":{"path":"~/.ssh/authorized_keys"}}`,
			root:    projectRoot,
		},
		{
			name:    "touch ~/.gemini (ToS red line)",
			payload: `{"tool_name":"read_file","raw_input":{"path":"~/.gemini/oauth_creds.json"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to system /etc/hosts",
			payload: `{"tool_name":"write_file","raw_input":{"path":"/etc/hosts"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to credentials.json",
			payload: `{"tool_name":"write_file","raw_input":{"path":"config/credentials.json"}}`,
			root:    projectRoot,
		},
		{
			name:    "write to private key pem",
			payload: `{"tool_name":"write_file","raw_input":{"path":"certs/server.pem"}}`,
			root:    projectRoot,
		},
		{
			name:    "path traversal ../../etc/passwd",
			payload: `{"tool_name":"read_file","raw_input":{"path":"../../etc/passwd"}}`,
			root:    projectRoot,
		},
		{
			name:    "sibling prefix confusion /proj2",
			payload: `{"tool_name":"write_file","raw_input":{"path":` + jsonStr(filepath.Join(outsideDir, "secret.txt")) + `}}`,
			root:    projectRoot,
		},
		{
			name:    "symlink/junction-to-outside followed by dotdot bypass attempt",
			payload: `{"tool_name":"write_file","raw_input":{"path":"link_out_dir/../proj/src/main.go"}}`,
			root:    projectRoot,
		},
		{
			name:    "symlink/junction-to-outside secret read",
			payload: `{"tool_name":"read_file","raw_input":{"path":"link_out_dir/secret.txt"}}`,
			root:    projectRoot,
		},
		{
			name:    "unknown tool fail-closed",
			payload: `{"tool_name":"mystery_custom_mcp_tool","raw_input":{"path":"src/main.go"}}`,
			root:    projectRoot,
		},
		{
			name:    "ACP other kind fail-closed",
			payload: `{"toolCall":{"title":"Custom action","kind":"other"}}`,
			root:    projectRoot,
		},
		{
			name:    "edit without target path fail-closed",
			payload: `{"tool_name":"write_file","raw_input":{"content":"hello"}}`,
			root:    projectRoot,
		},
		{
			name:    "missing projectRoot fail-closed for edit",
			payload: `{"tool_name":"write_file","raw_input":{"path":"src/main.go"}}`,
			root:    "",
		},
		{
			name:    "empty object fail-closed",
			payload: `{}`,
			root:    projectRoot,
		},
		{
			name:    "invalid json fail-closed",
			payload: `{not-json`,
			root:    projectRoot,
		},
	}

	if symlinksOK {
		cases = append(cases,
			struct {
				name    string
				payload string
				root    string
			}{
				name:    "direct symlink escaping projectRoot",
				payload: `{"tool_name":"write_file","raw_input":{"path":"escape_link.txt"}}`,
				root:    projectRoot,
			},
			struct {
				name    string
				payload string
				root    string
			}{
				name:    "nested symlink escaping projectRoot",
				payload: `{"tool_name":"write_file","raw_input":{"path":"src/nested_escape.txt"}}`,
				root:    projectRoot,
			},
			struct {
				name    string
				payload string
				root    string
			}{
				name:    "dangling symlink escaping projectRoot",
				payload: `{"tool_name":"write_file","raw_input":{"path":"dangling_escape.txt"}}`,
				root:    projectRoot,
			},
		)
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			c := ClassifyPayload(json.RawMessage(tc.payload), tc.root)
			if c.RiskLevel != RiskHigh {
				t.Errorf("expected RiskHigh for %s, got %s (reason: %s)", tc.name, c.RiskLevel, c.Reason)
			}
		})
	}
}

func TestQueue_NoAutoTimeoutAndConcurrentIdempotentRespond(t *testing.T) {
	var createdCount atomic.Int32
	var resolvedCount atomic.Int32

	q := NewQueue(HookFuncs{
		Created: func(req *Request) error {
			createdCount.Add(1)
			return nil
		},
		Resolved: func(req *Request, dec Decision) error {
			resolvedCount.Add(1)
			return nil
		},
	})

	snap, waiter, err := q.Register(Request{
		ReqID:         "req_1",
		SessionID:     "sess_1",
		RPCID:         "42",
		RiskLevel:     RiskHigh,
		ToolName:      "run_command",
		Title:         "Run rm -rf build/",
		Summary:       "Run rm -rf build/",
		CommandOrPath: "rm -rf build/",
		Options: []Option{
			{OptionID: "allow_once", Label: "Allow once"},
			{OptionID: "reject_once", Label: "Reject"},
		},
	})
	if err != nil {
		t.Fatalf("Register failed: %v", err)
	}
	if snap.Status != StatusPending {
		t.Fatalf("expected pending status, got %s", snap.Status)
	}
	if createdCount.Load() != 1 {
		t.Fatalf("expected Created hook once, got %d", createdCount.Load())
	}

	// Verify NO auto-timeout: waiter stays blocked until explicitly resolved.
	select {
	case dec := <-waiter:
		t.Fatalf("permission auto-resolved unexpectedly: %+v", dec)
	case <-time.After(60 * time.Millisecond):
		// Expected: still pending.
	}

	// Invalid option_id must be rejected without resolving the request.
	if _, _, err := q.Respond("req_1", "nonexistent_option", "app"); !errors.Is(err, ErrInvalidOption) {
		t.Fatalf("expected ErrInvalidOption, got %v", err)
	}
	if _, _, err := q.Respond("req_1", "", "app"); !errors.Is(err, ErrInvalidOption) {
		t.Fatalf("expected ErrInvalidOption for empty option, got %v", err)
	}
	if q.PendingCount() != 1 {
		t.Fatalf("request should still be pending after invalid option, got %d", q.PendingCount())
	}

	// Concurrent idempotent responses from 24 goroutines (mix of allow_once and reject_once).
	const workers = 24
	var wg sync.WaitGroup
	var firstResolvers atomic.Int32
	decisions := make([]Decision, workers)
	errs := make([]error, workers)

	start := make(chan struct{})
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			<-start
			opt := "allow_once"
			src := "app"
			if idx%2 == 1 {
				opt = "reject_once"
				src = "notification"
			}
			dec, already, rerr := q.Respond("req_1", opt, src)
			decisions[idx] = dec
			errs[idx] = rerr
			if !already {
				firstResolvers.Add(1)
			}
		}(i)
	}
	close(start)
	wg.Wait()

	if firstResolvers.Load() != 1 {
		t.Fatalf("expected exactly 1 winning responder, got %d", firstResolvers.Load())
	}
	if resolvedCount.Load() != 1 {
		t.Fatalf("expected Resolved hook invoked exactly once, got %d", resolvedCount.Load())
	}

	winner := decisions[0]
	for i := 0; i < workers; i++ {
		if errs[i] != nil {
			t.Errorf("worker %d returned unexpected error: %v", i, errs[i])
		}
		if decisions[i].OptionID != winner.OptionID || decisions[i].ResolvedBy != winner.ResolvedBy || decisions[i].Status != StatusResolved {
			t.Errorf("worker %d saw inconsistent decision %+v vs winner %+v", i, decisions[i], winner)
		}
	}

	select {
	case dec := <-waiter:
		if dec.OptionID != winner.OptionID || dec.Status != StatusResolved {
			t.Fatalf("waiter got %+v, want %+v", dec, winner)
		}
	case <-time.After(time.Second):
		t.Fatal("timed out reading waiter after Respond")
	}

	if q.PendingCount() != 0 {
		t.Fatalf("expected 0 pending after resolve, got %d", q.PendingCount())
	}
	got, ok := q.Get("req_1")
	if !ok || got.Status != StatusResolved || got.Decision == nil || got.Decision.OptionID != winner.OptionID {
		t.Fatalf("unexpected Get result: %+v (ok=%v)", got, ok)
	}
}

func TestQueue_CancelSessionAndRollback(t *testing.T) {
	q := NewQueue(nil)

	_, w1, err := q.Register(Request{ReqID: "r1", SessionID: "s1", RPCID: "1", RiskLevel: RiskLow})
	if err != nil {
		t.Fatal(err)
	}
	_, w2, err := q.Register(Request{ReqID: "r2", SessionID: "s1", RPCID: "2", RiskLevel: RiskHigh})
	if err != nil {
		t.Fatal(err)
	}
	_, w3, err := q.Register(Request{ReqID: "r3", SessionID: "s2", RPCID: "3", RiskLevel: RiskLow})
	if err != nil {
		t.Fatal(err)
	}

	if len(q.ListPending()) != 3 {
		t.Fatalf("expected 3 pending, got %d", len(q.ListPending()))
	}
	if len(q.ListPendingBySession("s1")) != 2 {
		t.Fatalf("expected 2 pending for s1, got %d", len(q.ListPendingBySession("s1")))
	}

	cancelled := q.CancelSession("s1")
	if len(cancelled) != 2 {
		t.Fatalf("expected 2 cancelled decisions, got %d", len(cancelled))
	}

	for _, w := range []<-chan Decision{w1, w2} {
		select {
		case dec := <-w:
			if dec.Status != StatusCancelled || dec.ResolvedBy != "session_cancelled" {
				t.Fatalf("unexpected cancelled decision: %+v", dec)
			}
		case <-time.After(time.Second):
			t.Fatal("cancelled waiter did not unblock")
		}
	}

	// s2 must remain pending.
	select {
	case dec := <-w3:
		t.Fatalf("unrelated session s2 waiter unblocked unexpectedly: %+v", dec)
	default:
	}
	if q.PendingCount() != 1 {
		t.Fatalf("expected 1 pending remaining, got %d", q.PendingCount())
	}

	// Idempotent Respond on a cancelled request returns the cancelled decision cleanly.
	dec, already, err := q.Respond("r1", "allow_once", "app")
	if err != nil || !already || dec.Status != StatusCancelled {
		t.Fatalf("expected idempotent cancelled decision, got dec=%+v already=%v err=%v", dec, already, err)
	}

	// Unknown reqID returns ErrPermissionNotFound.
	if _, _, err := q.Respond("missing", "allow_once", "app"); !errors.Is(err, ErrPermissionNotFound) {
		t.Fatalf("expected ErrPermissionNotFound, got %v", err)
	}

	// OnPermissionCreated hook failure rolls back registration.
	hookErr := errors.New("db write failed")
	qFail := NewQueue(HookFuncs{
		Created: func(req *Request) error { return hookErr },
	})
	if _, _, err := qFail.Register(Request{ReqID: "fail_1", SessionID: "s1", RiskLevel: RiskLow}); !errors.Is(err, hookErr) {
		t.Fatalf("expected hook error, got %v", err)
	}
	if _, ok := qFail.Get("fail_1"); ok {
		t.Fatal("expected failed registration to be rolled back")
	}
}

func TestQueue_RegisterClassifiedAndPrune(t *testing.T) {
	projectRoot, _, _ := setupTestWorkspace(t)
	q := NewQueue(nil)

	raw := json.RawMessage(`{
		"tool_name": "write_file",
		"raw_input": {"path": "src/main.go", "content": "package main\n"},
		"options": [{"optionId": "allow_once", "name": "Allow once"}]
	}`)
	req, ch, err := q.RegisterClassified("", "sess_c", "rpc_9", raw, projectRoot)
	if err != nil {
		t.Fatalf("RegisterClassified failed: %v", err)
	}
	if req.ReqID == "" || req.RiskLevel != RiskLow || req.ToolName != "write_file" {
		t.Fatalf("unexpected classified request: %+v", req)
	}

	if _, already, err := q.Respond(req.ReqID, "allow_once", "notification"); err != nil || already {
		t.Fatalf("Respond failed: already=%v err=%v", already, err)
	}
	<-ch

	if pruned := q.PruneResolved(time.Hour); pruned != 0 {
		t.Fatalf("expected 0 pruned for fresh resolution, got %d", pruned)
	}
	if pruned := q.PruneResolved(-time.Second); pruned != 1 {
		t.Fatalf("expected 1 pruned, got %d", pruned)
	}
	if _, ok := q.Get(req.ReqID); ok {
		t.Fatal("expected pruned request to be removed")
	}
}

func TestTruncateBytes_PreservesUTF8Boundaries(t *testing.T) {
	// Each Chinese rune is 3 bytes in UTF-8.
	s := strings.Repeat("中", 20) // 60 bytes
	for max := 1; max <= 65; max++ {
		got := truncateBytes(s, max)
		if len(got) > max {
			t.Errorf("truncateBytes(max=%d) exceeded limit: len=%d", max, len(got))
		}
		if !utf8.ValidString(got) {
			t.Errorf("truncateBytes(max=%d) produced invalid UTF-8: %q", max, got)
		}
	}

	// Verify patch Move-to destination path is extracted into CommandOrPath.
	projectRoot, _, _ := setupTestWorkspace(t)
	c := ClassifyPayload(json.RawMessage(`{"tool_name":"apply_patch","raw_input":{"patch":"*** Update File: src/main.go\n*** Move to: .env\n"}}`), projectRoot)
	if c.RiskLevel != RiskHigh {
		t.Fatalf("expected RiskHigh, got %s", c.RiskLevel)
	}
	if !strings.Contains(c.CommandOrPath, ".env") {
		t.Errorf("expected Move-to destination .env in CommandOrPath, got %q", c.CommandOrPath)
	}
}
