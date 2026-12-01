package server

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

// TestHelperMockQuotaAgy runs as a cross-platform mock `agy -p /usage|/credits` subprocess
// on both Windows and Linux when GO_WANT_MOCK_QUOTA=1.
func TestHelperMockQuotaAgy(t *testing.T) {
	if os.Getenv("GO_WANT_MOCK_QUOTA") != "1" {
		return
	}
	mode := os.Getenv("MOCK_QUOTA_MODE")
	usageLog := os.Getenv("MOCK_QUOTA_USAGE_LOG")
	creditsLog := os.Getenv("MOCK_QUOTA_CREDITS_LOG")
	delayFlag := os.Getenv("MOCK_QUOTA_DELAY_FLAG")

	slashCmd := ""
	for _, arg := range os.Args {
		if arg == "/usage" || arg == "/credits" {
			slashCmd = arg
		}
	}

	if delayFlag != "" {
		if _, err := os.Stat(delayFlag); err == nil {
			time.Sleep(150 * time.Millisecond)
		}
	}

	appendLine := func(path string) {
		if path == "" {
			return
		}
		f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0600)
		if err == nil {
			_, _ = f.WriteString("1\n")
			_ = f.Close()
		}
	}

	switch mode {
	case "apikey_exit2":
		fmt.Fprintln(os.Stderr, "Account quota is not available when using GEMINI_API_KEY. Check AI Studio.")
		os.Exit(2)

	case "no_credits":
		if slashCmd == "/usage" {
			fmt.Println(`{"status":"SUCCESS","command":{"name":"usage","data":{"description":"OK","groups":[{"name":"Gemini Models","description":"Gemini 4","buckets":[{"id":"g-5h","name":"Five Hour","window":"5h","remaining_fraction":0.5,"reset_time":"2026-12-01T23:00:00Z"}]}]}}}`)
			os.Exit(0)
		}
		os.Exit(2)

	default:
		if slashCmd == "/usage" {
			appendLine(usageLog)
			fmt.Println(`{"conversation_id":"","status":"SUCCESS","response":"ok","command":{"name":"usage","data":{"description":"Shared group limits","groups":[{"name":"Gemini Models","description":"Gemini 4 Neon, Gemini 4 Carbon","buckets":[{"id":"gemini-weekly","name":"Weekly Limit Remaining","description":"Refreshes in 6 days","window":"weekly","remaining_fraction":0.918590486,"reset_time":"2026-12-08T08:01:17Z"},{"id":"gemini-5h","name":"Five Hour Limit Remaining","description":"Refreshes in 2 hours","window":"5h","remaining_fraction":1.25,"reset_time":"2026-12-01T23:01:17Z"}]},{"name":"Claude and GPT models","description":"Claude Opus 5.5, Claude Sonnet 5.5","buckets":[{"id":"3p-weekly","name":"Weekly Limit Remaining","window":"weekly","remaining_fraction":-0.1,"reset_time":"1970-01-01T08:00:00+08:00"},{"id":"3p-5h","name":"Five Hour Limit Remaining","window":"5h","remaining_fraction":1,"reset_time":"1970-01-01T00:00:00Z"}]}]}}}`)
			os.Exit(0)
		}
		if slashCmd == "/credits" {
			appendLine(creditsLog)
			fmt.Println(`{"conversation_id":"","status":"SUCCESS","response":"Remaining credits\t42.5\n","command":{"name":"credits","data":{"remaining_credits":42.5}}}`)
			os.Exit(0)
		}
		fmt.Fprintln(os.Stderr, "unknown command")
		os.Exit(1)
	}
}

func setupQuotaTestServer(t *testing.T, mockMode string, extraEnv []string) (*httptest.Server, *Server, string) {
	t.Helper()
	tmp := t.TempDir()
	projDir := filepath.Join(tmp, "repo")
	if err := os.MkdirAll(projDir, 0755); err != nil {
		t.Fatal(err)
	}

	rawTok, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}

	allExtra := append([]string{"GO_WANT_MOCK_QUOTA=1", "MOCK_QUOTA_MODE=" + mockMode}, extraEnv...)

	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "quota-test-bridge",
			Listen:      "127.0.0.1:0",
			TokenSHA256: tokHash,
		},
		Agy: config.AgyConfig{
			BinaryPath: os.Args[0],
			ExtraEnv:   allExtra,
		},
		Storage: config.StorageConfig{
			DataDir:            filepath.Join(tmp, "data"),
			UploadDir:          filepath.Join(tmp, "uploads"),
			MaxUploadMB:        5,
			AttachmentTTLHours: 168,
		},
		Projects: []config.ProjectConfig{
			{ID: "demo", Name: "Demo Repo", Path: projDir},
		},
	}

	st, err := store.Open(filepath.Join(tmp, "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })

	srv := New(Options{
		Config: cfg,
		Store:  st,
		ProcessFactory: func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperServerMockACP")
			cmd.Env = append(os.Environ(), "GO_WANT_SERVER_MOCK_ACP=1")
			return acp.StartProcessRPC(cmd, opts)
		},
	})
	srv.quota.cmdBuilder = func(ctx context.Context, _ string, args ...string) *exec.Cmd {
		fullArgs := append([]string{"-test.run=TestHelperMockQuotaAgy", "--"}, args...)
		return exec.CommandContext(ctx, os.Args[0], fullArgs...)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatalf("StartACP failed: %v", err)
	}

	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		ts.Close()
		srv.Shutdown()
	})
	return ts, srv, rawTok
}

func countLines(t *testing.T, path string) int {
	t.Helper()
	b, err := os.ReadFile(path)
	if os.IsNotExist(err) {
		return 0
	}
	if err != nil {
		t.Fatal(err)
	}
	trimmed := strings.TrimSpace(string(b))
	if trimmed == "" {
		return 0
	}
	return len(strings.Split(trimmed, "\n"))
}

func TestGetQuotaFullMergeNormalizationCacheRefreshAndSingleFlight(t *testing.T) {
	logDir := t.TempDir()
	usageLog := filepath.Join(logDir, "usage.log")
	creditsLog := filepath.Join(logDir, "credits.log")
	delayFlag := filepath.Join(logDir, "delay.flag")

	ts, _, token := setupQuotaTestServer(t, "full", []string{
		"MOCK_QUOTA_ENV=1",
		"MOCK_QUOTA_USAGE_LOG=" + usageLog,
		"MOCK_QUOTA_CREDITS_LOG=" + creditsLog,
		"MOCK_QUOTA_DELAY_FLAG=" + delayFlag,
	})

	// 1. Unauthorized -> 401 UNAUTHORIZED.
	rUnauth := doReq(t, "GET", ts.URL+"/api/v1/quota", "", nil, "")
	_ = rUnauth.Body.Close()
	if rUnauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 without token, got %d", rUnauth.StatusCode)
	}
	rBadTok := doReq(t, "GET", ts.URL+"/api/v1/quota", "bad-token", nil, "")
	_ = rBadTok.Body.Close()
	if rBadTok.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401 with invalid token, got %d", rBadTok.StatusCode)
	}

	// 2. Create an ACP session so PoolManager captures `_meta.antigravity.tier`.
	rc := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo"}`), "application/json")
	if rc.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 create session, got %d", rc.StatusCode)
	}
	_ = rc.Body.Close()

	// 3. First GET /api/v1/quota -> merges /usage, /credits, and cached ACP tier.
	r1 := doReq(t, "GET", ts.URL+"/api/v1/quota", token, nil, "")
	raw1, _ := io.ReadAll(r1.Body)
	_ = r1.Body.Close()
	if r1.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 GET /api/v1/quota, got %d: %s", r1.StatusCode, string(raw1))
	}

	var snap QuotaSnapshot
	if err := json.Unmarshal(raw1, &snap); err != nil {
		t.Fatalf("unmarshal QuotaSnapshot: %v (%s)", err, string(raw1))
	}
	if !snap.Available || snap.UnavailableReason != "" {
		t.Fatalf("expected available=true, got %+v", snap)
	}
	if snap.Tier == nil || snap.Tier.Name != "Google AI Ultra" || snap.Tier.ID != "g1-ultra-tier" {
		t.Fatalf("expected cached ACP tier merged, got %+v", snap.Tier)
	}
	if snap.Description != "Shared group limits" || snap.FetchedAt == "" {
		t.Fatalf("unexpected description/fetched_at: %+v", snap)
	}
	if !snap.Credits.Available || snap.Credits.RemainingCredits != 42.5 {
		t.Fatalf("unexpected credits: %+v", snap.Credits)
	}
	if len(snap.Groups) != 2 || len(snap.Groups[0].Buckets) != 2 || len(snap.Groups[1].Buckets) != 2 {
		t.Fatalf("unexpected groups/buckets: %+v", snap.Groups)
	}

	// Verify rounding, clamping [0, 1], and 1970 epoch reset_time normalization.
	bGemWeekly := snap.Groups[0].Buckets[0]
	if bGemWeekly.RemainingPercent != 91.9 || bGemWeekly.ResetTime != "2026-12-08T08:01:17Z" {
		t.Fatalf("unexpected gemini-weekly bucket: %+v", bGemWeekly)
	}
	bGem5h := snap.Groups[0].Buckets[1]
	if bGem5h.RemainingFraction != 1 || bGem5h.RemainingPercent != 100 {
		t.Fatalf("expected fraction > 1 clamped to 1 (100%%), got %+v", bGem5h)
	}
	b3pWeekly := snap.Groups[1].Buckets[0]
	if b3pWeekly.RemainingFraction != 0 || b3pWeekly.RemainingPercent != 0 || b3pWeekly.ResetTime != "" {
		t.Fatalf("expected negative fraction clamped to 0 and epoch+08:00 normalized to empty, got %+v", b3pWeekly)
	}
	b3p5h := snap.Groups[1].Buckets[1]
	if b3p5h.RemainingFraction != 1 || b3p5h.RemainingPercent != 100 || b3p5h.ResetTime != "" {
		t.Fatalf("expected 1970-01-01T00:00:00Z reset_time normalized to empty, got %+v", b3p5h)
	}

	if countLines(t, usageLog) != 1 || countLines(t, creditsLog) != 1 {
		t.Fatalf("expected 1 usage & 1 credits invocation, got usage=%d credits=%d", countLines(t, usageLog), countLines(t, creditsLog))
	}

	// 4. Second GET /api/v1/quota within 60s TTL -> cache HIT (zero subprocess invocations).
	r2 := doReq(t, "GET", ts.URL+"/api/v1/quota", token, nil, "")
	_ = r2.Body.Close()
	if r2.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on cached GET /api/v1/quota, got %d", r2.StatusCode)
	}
	if countLines(t, usageLog) != 1 || countLines(t, creditsLog) != 1 {
		t.Fatalf("expected TTL cache hit with zero extra runs, got usage=%d credits=%d", countLines(t, usageLog), countLines(t, creditsLog))
	}

	// 5. GET /api/v1/quota?refresh=true -> bypasses TTL cache.
	r3 := doReq(t, "GET", ts.URL+"/api/v1/quota?refresh=true", token, nil, "")
	_ = r3.Body.Close()
	if r3.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on refresh=true, got %d", r3.StatusCode)
	}
	if countLines(t, usageLog) != 2 || countLines(t, creditsLog) != 2 {
		t.Fatalf("expected refresh=true to execute subprocesses once more, got usage=%d credits=%d", countLines(t, usageLog), countLines(t, creditsLog))
	}

	// 6. Single-flight concurrency: 6 concurrent refresh=true calls share ONE subprocess execution.
	if err := os.WriteFile(delayFlag, []byte("1"), 0600); err != nil {
		t.Fatal(err)
	}
	const workers = 6
	var wg sync.WaitGroup
	errs := make(chan error, workers)
	for i := 0; i < workers; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			resp := doReq(t, "GET", ts.URL+"/api/v1/quota?refresh=true", token, nil, "")
			defer resp.Body.Close()
			if resp.StatusCode != http.StatusOK {
				errs <- fmt.Errorf("unexpected status %d", resp.StatusCode)
				return
			}
			var s QuotaSnapshot
			if err := json.NewDecoder(resp.Body).Decode(&s); err != nil {
				errs <- err
				return
			}
			if !s.Available || len(s.Groups) != 2 {
				errs <- fmt.Errorf("unexpected concurrent snapshot: %+v", s)
			}
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatalf("concurrent quota call failed: %v", err)
	}
	if countLines(t, usageLog) != 3 || countLines(t, creditsLog) != 3 {
		t.Fatalf("expected single-flight to collapse 6 concurrent calls into 1 run (total=3), got usage=%d credits=%d", countLines(t, usageLog), countLines(t, creditsLog))
	}
}

func TestGetQuotaExitCode2GracefulUnavailableAndCreditsFallback(t *testing.T) {
	// Case A: Exit code 2 (e.g., GEMINI_API_KEY mode) -> HTTP 200 with available=false, non-null groups=[].
	tsA, _, tokenA := setupQuotaTestServer(t, "apikey_exit2", nil)

	rA := doReq(t, "GET", tsA.URL+"/api/v1/quota", tokenA, nil, "")
	rawA, _ := io.ReadAll(rA.Body)
	_ = rA.Body.Close()
	if rA.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 OK on exit code 2 (never 500), got %d: %s", rA.StatusCode, string(rawA))
	}
	if !strings.Contains(string(rawA), `"groups":[]`) {
		t.Fatalf("expected non-null empty JSON array for groups, got: %s", string(rawA))
	}
	var snapA QuotaSnapshot
	if err := json.Unmarshal(rawA, &snapA); err != nil {
		t.Fatalf("unmarshal snapA: %v", err)
	}
	if snapA.Available || !strings.Contains(snapA.UnavailableReason, "GEMINI_API_KEY") || snapA.Credits.Available {
		t.Fatalf("unexpected exit-2 snapshot: %+v", snapA)
	}

	// Case B: /usage succeeds while /credits fails -> HTTP 200 available=true, credits.available=false.
	tsB, _, tokenB := setupQuotaTestServer(t, "no_credits", nil)
	rB := doReq(t, "GET", tsB.URL+"/api/v1/quota", tokenB, nil, "")
	rawB, _ := io.ReadAll(rB.Body)
	_ = rB.Body.Close()
	if rB.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 OK when only /credits fails, got %d: %s", rB.StatusCode, string(rawB))
	}
	var snapB QuotaSnapshot
	if err := json.Unmarshal(rawB, &snapB); err != nil {
		t.Fatalf("unmarshal snapB: %v", err)
	}
	if !snapB.Available || len(snapB.Groups) != 1 || snapB.Groups[0].Buckets[0].RemainingPercent != 50.0 || snapB.Credits.Available {
		t.Fatalf("unexpected partial credits fallback snapshot: %+v", snapB)
	}
}
