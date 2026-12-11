package permission

import (
	"encoding/json"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"
)

func TestPermissionQueueHookOrdering(t *testing.T) {
	createdEntered := make(chan struct{})
	releaseCreated := make(chan struct{})
	var (
		mu    sync.Mutex
		order []string
	)
	q := NewQueue(HookFuncs{
		Created: func(req *Request) error {
			close(createdEntered)
			<-releaseCreated
			mu.Lock()
			order = append(order, "created:"+req.ReqID)
			mu.Unlock()
			return nil
		},
		Resolved: func(req *Request, dec Decision) error {
			mu.Lock()
			order = append(order, "resolved:"+req.ReqID)
			mu.Unlock()
			return nil
		},
	})

	regDone := make(chan error, 1)
	go func() {
		_, _, err := q.Register(Request{
			ReqID:     "perm-race",
			SessionID: "s1",
			RiskLevel: RiskHigh,
			Options:   []Option{{OptionID: "allow_once", Kind: "allow_once"}},
		})
		regDone <- err
	}()
	<-createdEntered

	respDone := make(chan error, 1)
	go func() {
		_, _, err := q.Respond("perm-race", "allow_once", "app")
		respDone <- err
	}()

	time.Sleep(30 * time.Millisecond)
	close(releaseCreated)

	if err := <-regDone; err != nil {
		t.Fatalf("Register error: %v", err)
	}
	if err := <-respDone; err != nil {
		t.Fatalf("Respond error: %v", err)
	}

	mu.Lock()
	defer mu.Unlock()
	if len(order) != 2 || order[0] != "created:perm-race" || order[1] != "resolved:perm-race" {
		t.Fatalf("expected created before resolved, got %v", order)
	}
}

func TestClassifyPayloadWave1Hardening(t *testing.T) {
	root := t.TempDir()
	if err := os.WriteFile(filepath.Join(root, "main.go"), []byte("package main\n"), 0600); err != nil {
		t.Fatal(err)
	}

	highRiskCases := []struct {
		name    string
		payload string
		root    string
	}{
		{"trailing dot env", `{"toolName":"read_file","rawInput":{"path":".env."}}`, root},
		{"ntfs ads env", `{"toolName":"read_file","rawInput":{"path":".env:$DATA"}}`, root},
		{"trailing dot git hook", `{"toolName":"read_file","rawInput":{"path":".git./hooks/pre-commit"}}`, root},
		{"trailing dot gemini", `{"toolName":"read_file","rawInput":{"path":".gemini./oauth.json"}}`, root},
		{"ntfs ads gemini", `{"toolName":"read_file","rawInput":{"path":".gemini:$DATA"}}`, root},
		{"codex dir", `{"toolName":"read_file","rawInput":{"path":".codex/auth.json"}}`, root},
		{"claude dir", `{"toolName":"read_file","rawInput":{"path":".claude/settings.json"}}`, root},
		{"malicious namespace prefix", `{"toolName":"shell_exec:read_file","rawInput":{"path":"main.go"}}`, root},
		{"untrusted slash namespace", `{"toolName":"evil/read_file","rawInput":{"path":"main.go"}}`, root},
		{"empty projectRoot on path-optional read", `{"toolName":"grep_search","rawInput":{"query":"secret"}}`, ""},
		{"nested destructive boolean flag", `{"toolName":"write_file","rawInput":{"path":"main.go","options":{"delete":true}}}`, root},
	}
	for _, tc := range highRiskCases {
		t.Run(tc.name, func(t *testing.T) {
			c := ClassifyPayload(json.RawMessage(tc.payload), tc.root)
			if c.RiskLevel != RiskHigh {
				t.Fatalf("expected RiskHigh for %s, got %s (%s)", tc.name, c.RiskLevel, c.Reason)
			}
		})
	}

	safe := ClassifyPayload(json.RawMessage(`{"toolName":"builtin:read_file","rawInput":{"path":"main.go"}}`), root)
	if safe.RiskLevel != RiskLow {
		t.Fatalf("expected RiskLow for builtin:read_file inside root, got %s (%s)", safe.RiskLevel, safe.Reason)
	}
}
