package server

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

type discoveryMockSession struct {
	SessionID string `json:"sessionId"`
	Cwd       string `json:"cwd"`
	Title     string `json:"title"`
	UpdatedAt string `json:"updatedAt"`
	Pool      string `json:"pool"`
}

// TestHelperDiscoveryMockACP simulates multi-app-data-dir `agy acp` pools with strict pool isolation,
// configurable `session/list` delay, and arbitrary mixed native + URI-style session cwds.
func TestHelperDiscoveryMockACP(t *testing.T) {
	if os.Getenv("GO_WANT_DISCOVERY_MOCK_ACP") != "1" {
		return
	}
	pool := os.Getenv("MOCK_ACP_POOL")
	specPath := os.Getenv("MOCK_DISCOVERY_SPEC")
	delayMs := 0
	if rawDelay := strings.TrimSpace(os.Getenv("MOCK_DISCOVERY_DELAY_MS")); rawDelay != "" {
		_, _ = fmt.Sscanf(rawDelay, "%d", &delayMs)
	}

	var allSpecs []discoveryMockSession
	if raw, err := os.ReadFile(specPath); err == nil {
		_ = json.Unmarshal(raw, &allSpecs)
	}

	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)
	var outMu sync.Mutex
	send := func(v any) {
		b, _ := json.Marshal(v)
		outMu.Lock()
		fmt.Fprintln(os.Stdout, string(b))
		outMu.Unlock()
	}

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		var env struct {
			ID     json.RawMessage `json:"id"`
			Method string          `json:"method"`
			Params json.RawMessage `json:"params"`
		}
		if err := json.Unmarshal([]byte(line), &env); err != nil {
			continue
		}

		switch env.Method {
		case "initialize":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"protocolVersion": 1,
					"agentInfo":       map[string]any{"name": "DiscoveryMockACP", "version": "1.5.21-mock"},
					"agentCapabilities": map[string]any{
						"loadSession":        true,
						"promptCapabilities": map[string]any{"image": true, "embeddedContext": true},
					},
				},
			})

		case "session/list":
			if delayMs > 0 {
				time.Sleep(time.Duration(delayMs) * time.Millisecond)
			}
			out := make([]map[string]any, 0)
			for _, sp := range allSpecs {
				spPool := sp.Pool
				if spPool == "" {
					spPool = acp.PoolStandard
				}
				if spPool != pool {
					continue
				}
				cwdVal := sp.Cwd
				if cwdVal == "__PROCESS_WD__" {
					if wd, err := os.Getwd(); err == nil {
						cwdVal = wd
					}
				}
				out = append(out, map[string]any{
					"sessionId": sp.SessionID,
					"cwd":       cwdVal,
					"title":     sp.Title,
					"updatedAt": sp.UpdatedAt,
				})
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result":  map[string]any{"sessions": out},
			})

		case "session/load", "session/resume":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			ownerPool := ""
			for _, sp := range allSpecs {
				if sp.SessionID == p.SessionID {
					ownerPool = sp.Pool
					if ownerPool == "" {
						ownerPool = acp.PoolStandard
					}
					break
				}
			}
			if ownerPool == "" || ownerPool != pool {
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      env.ID,
					"error": map[string]any{
						"code":    -32002,
						"message": fmt.Sprintf("Session not found: %s belongs to another app data dir", p.SessionID),
					},
				})
				continue
			}
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId":     p.SessionID,
					"configOptions": []any{},
					"modes":         map[string]any{"currentModeId": "default", "availableModes": []any{}},
				},
			})

		case "session/new":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId":     fmt.Sprintf("disc-warm-%s-%s", pool, string(env.ID)),
					"configOptions": []any{},
					"modes":         map[string]any{"currentModeId": "default", "availableModes": []any{}},
				},
			})

		case "session/close":
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result":  map[string]any{},
			})
		}
	}
	os.Exit(0)
}

func toACPURIStylePath(nativePath string) string {
	clean := filepath.Clean(nativePath)
	if runtime.GOOS == "windows" && len(clean) >= 2 && clean[1] == ':' {
		drive := strings.ToLower(clean[:1])
		rest := filepath.ToSlash(clean[2:])
		segs := strings.Split(rest, "/")
		for i, seg := range segs {
			segs[i] = url.PathEscape(seg)
		}
		return "/" + drive + "%3A" + strings.Join(segs, "/")
	}
	return "file://" + clean
}

func setupDiscoveryTestServer(
	t *testing.T,
	autoDiscover bool,
	initialProjects []config.ProjectConfig,
	extraAppDirs []string,
	specs []discoveryMockSession,
	delayMs int,
) (*httptest.Server, *Server, string, string, string) {
	t.Helper()
	tmp := t.TempDir()
	specPath := filepath.Join(tmp, "discovery-specs.json")
	rawSpecs, err := json.Marshal(specs)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(specPath, rawSpecs, 0600); err != nil {
		t.Fatal(err)
	}

	rawTok, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}

	defaultCwd := filepath.Join(tmp, "default-workspace")
	if err := os.MkdirAll(defaultCwd, 0755); err != nil {
		t.Fatal(err)
	}

	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "discovery-test",
			Listen:      "127.0.0.1:8787",
			TokenSHA256: tokHash,
		},
		Agy: config.AgyConfig{
			BinaryPath:             "agy",
			DefaultCwd:             defaultCwd,
			AppDataDir:             "antigravity",
			ExtraAppDataDirs:       extraAppDirs,
			AutoDiscoverWorkspaces: autoDiscover,
		},
		Storage: config.StorageConfig{
			DataDir:            filepath.Join(tmp, "data"),
			UploadDir:          filepath.Join(tmp, "uploads"),
			MaxUploadMB:        5,
			AttachmentTTLHours: 168,
		},
		Projects: initialProjects,
	}
	if err := cfg.ApplyDefaults(); err != nil {
		t.Fatal(err)
	}
	cfgPath := filepath.Join(tmp, "config.yaml")
	if err := config.Save(cfgPath, cfg); err != nil {
		t.Fatal(err)
	}

	st, err := store.Open(filepath.Join(tmp, "data", "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })

	srv := New(Options{
		Config:     cfg,
		ConfigPath: cfgPath,
		Store:      st,
		ProcessFactory: func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperDiscoveryMockACP")
			if opts.Dir != "" {
				cmd.Dir = opts.Dir
			}
			cmd.Env = append(os.Environ(),
				"GO_WANT_DISCOVERY_MOCK_ACP=1",
				"MOCK_ACP_POOL="+pool,
				"MOCK_DISCOVERY_SPEC="+specPath,
				fmt.Sprintf("MOCK_DISCOVERY_DELAY_MS=%d", delayMs),
			)
			return acp.StartProcessRPC(cmd, opts)
		},
	})

	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatalf("StartACP failed: %v", err)
	}
	if delayMs == 0 {
		waitWarmCond(t, 5*time.Second, "warm startup seed and initial discovery sync", func() bool {
			return srv.warmPool.Snapshot().ReadyCount == cfg.WarmPoolInitialIdle() && srv.hasCompletedInitialSync()
		})
	}

	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		ts.Close()
		srv.Shutdown()
	})
	return ts, srv, rawTok, cfgPath, defaultCwd
}

func TestAutoDiscoverWorkspacesMultiPoolAndGeminiExclusion(t *testing.T) {
	base := t.TempDir()
	wsAlpha := filepath.Join(base, "work", "alpha-app")
	wsAlphaDupBase := filepath.Join(base, "personal", "alpha-app")
	wsUnicode := filepath.Join(base, "测试 项目")
	wsCLI := filepath.Join(base, "cli-tools")
	wsMissing := filepath.Join(base, "deleted-old-repo")

	for _, d := range []string{wsAlpha, wsAlphaDupBase, wsUnicode, wsCLI} {
		if err := os.MkdirAll(d, 0755); err != nil {
			t.Fatal(err)
		}
	}

	home, _ := os.UserHomeDir()
	geminiPath := ""
	uriGeminiPath := ""
	if home != "" {
		geminiPath = filepath.Join(home, ".gemini", "antigravity")
		uriGeminiPath = toACPURIStylePath(geminiPath)
	}

	alphaVariant := toACPURIStylePath(wsAlpha)
	alphaCaseVariant := wsAlpha
	if runtime.GOOS == "windows" {
		alphaCaseVariant = strings.ToUpper(wsAlpha) + `\`
	}

	specs := []discoveryMockSession{
		{SessionID: "s-app-1", Cwd: wsAlpha, Title: "Alpha Native", UpdatedAt: "2026-12-01T10:00:00Z", Pool: acp.PoolStandard},
		{SessionID: "s-app-2", Cwd: alphaVariant, Title: "Alpha URI", UpdatedAt: "2026-12-01T10:01:00Z", Pool: acp.PoolStandard},
		{SessionID: "s-app-3", Cwd: alphaCaseVariant, Title: "Alpha Case", UpdatedAt: "2026-12-01T10:02:00Z", Pool: acp.PoolStandard},
		{SessionID: "s-app-dupbase", Cwd: wsAlphaDupBase, Title: "Second Alpha Folder", UpdatedAt: "2026-12-01T10:03:00Z", Pool: acp.PoolStandard},
		{SessionID: "s-app-unicode", Cwd: toACPURIStylePath(wsUnicode), Title: "Unicode Folder", UpdatedAt: "2026-12-01T10:04:00Z", Pool: acp.PoolStandard},
		{SessionID: "s-app-empty", Cwd: "", Title: "Empty Cwd Session", UpdatedAt: "2026-12-01T10:05:00Z", Pool: acp.PoolStandard},
		{SessionID: "s-app-missing", Cwd: wsMissing, Title: "Deleted Dir Session", UpdatedAt: "2026-12-01T10:06:00Z", Pool: acp.PoolStandard},
		{SessionID: "s-cli-1", Cwd: toACPURIStylePath(wsCLI), Title: "CLI Repo Session", UpdatedAt: "2026-12-01T10:07:00Z", Pool: acp.PoolForAppDataDir("antigravity-cli")},
	}
	if geminiPath != "" {
		specs = append(specs,
			discoveryMockSession{SessionID: "s-app-gemini", Cwd: geminiPath, Title: "Gemini Native", UpdatedAt: "2026-12-01T10:08:00Z", Pool: acp.PoolStandard},
			discoveryMockSession{SessionID: "s-app-gemini-uri", Cwd: uriGeminiPath, Title: "Gemini URI", UpdatedAt: "2026-12-01T10:09:00Z", Pool: acp.PoolStandard},
		)
	}

	// Delay session/list by 250ms to verify GET /api/v1/projects coalesces onto the in-flight initial sync
	// instead of returning an empty projects list on first paint!
	ts, _, token, cfgPath, defaultCwd := setupDiscoveryTestServer(
		t,
		true,
		nil,
		[]string{"antigravity-cli"},
		specs,
		250,
	)

	// 1. Immediately hit GET /api/v1/projects right after StartACP -> MUST reflect all 4 unique discovered workspaces!
	rProj := doReq(t, "GET", ts.URL+"/api/v1/projects", token, nil, "")
	rawProj, _ := io.ReadAll(rProj.Body)
	_ = rProj.Body.Close()
	if rProj.StatusCode != http.StatusOK {
		t.Fatalf("GET /projects status=%d: %s", rProj.StatusCode, string(rawProj))
	}
	var projResp struct {
		Projects []struct {
			ID   string `json:"id"`
			Name string `json:"name"`
			Path string `json:"path"`
		} `json:"projects"`
	}
	if err := json.Unmarshal(rawProj, &projResp); err != nil {
		t.Fatal(err)
	}
	if len(projResp.Projects) != 4 {
		t.Fatalf("expected exactly 4 deduplicated auto-discovered projects (no .gemini, no missing dir), got %d: %+v", len(projResp.Projects), projResp.Projects)
	}

	projByID := map[string]string{}
	for _, p := range projResp.Projects {
		if config.IsGeminiPath(p.Path) {
			t.Fatalf("CRITICAL: .gemini path leaked into discovered projects: %+v", p)
		}
		if _, dup := projByID[p.ID]; dup {
			t.Fatalf("duplicate auto-discovered project id: %q", p.ID)
		}
		projByID[p.ID] = p.Path
	}

	// Verify config.yaml on disk persisted all 4 discovered projects cleanly.
	persisted, err := config.Load(cfgPath, config.LoadOptions{SkipPermCheck: true})
	if err != nil {
		t.Fatalf("reload persisted config.yaml failed: %v", err)
	}
	if len(persisted.Projects) != 4 {
		t.Fatalf("expected 4 persisted projects in config.yaml, got %d: %+v", len(persisted.Projects), persisted.Projects)
	}

	// 2. GET /api/v1/sessions -> returns all sessions from BOTH antigravity and antigravity-cli!
	rSess := doReq(t, "GET", ts.URL+"/api/v1/sessions", token, nil, "")
	rawSess, _ := io.ReadAll(rSess.Body)
	_ = rSess.Body.Close()
	if rSess.StatusCode != http.StatusOK {
		t.Fatalf("GET /sessions status=%d: %s", rSess.StatusCode, string(rawSess))
	}
	var sessResp struct {
		Sessions []store.Session `json:"sessions"`
	}
	if err := json.Unmarshal(rawSess, &sessResp); err != nil {
		t.Fatal(err)
	}
	if len(sessResp.Sessions) != len(specs) {
		t.Fatalf("expected %d imported sessions, got %d: %+v", len(specs), len(sessResp.Sessions), sessResp.Sessions)
	}

	sessByID := map[string]store.Session{}
	for _, s := range sessResp.Sessions {
		sessByID[s.SessionID] = s
		if config.IsGeminiPath(s.Cwd) {
			t.Fatalf("CRITICAL: .gemini cwd stored on session %s: %q", s.SessionID, s.Cwd)
		}
	}

	// s-app-1, s-app-2 (URI), and s-app-3 (case-variant) MUST all share the exact same project_id!
	if sessByID["s-app-1"].ProjectID == "" ||
		sessByID["s-app-1"].ProjectID != sessByID["s-app-2"].ProjectID ||
		sessByID["s-app-1"].ProjectID != sessByID["s-app-3"].ProjectID {
		t.Fatalf("expected deduplicated project_id across native/URI/case variants: %+v / %+v / %+v",
			sessByID["s-app-1"], sessByID["s-app-2"], sessByID["s-app-3"])
	}
	// s-app-dupbase must have a distinct project_id from s-app-1!
	if sessByID["s-app-dupbase"].ProjectID == "" || sessByID["s-app-dupbase"].ProjectID == sessByID["s-app-1"].ProjectID {
		t.Fatalf("expected distinct project_id for colliding folder basename: %+v vs %+v",
			sessByID["s-app-dupbase"], sessByID["s-app-1"])
	}
	// Unicode folder decoded cleanly and assigned a project_id!
	if sessByID["s-app-unicode"].ProjectID == "" || !config.PathsEqual(sessByID["s-app-unicode"].Cwd, wsUnicode) {
		t.Fatalf("expected unicode workspace matched: %+v", sessByID["s-app-unicode"])
	}
	// Empty, missing, and .gemini sessions MUST be imported as No Project (project_id = "") with safe defaultWorkspace cwd!
	for _, id := range []string{"s-app-empty", "s-app-missing"} {
		if sessByID[id].ProjectID != "" || !config.PathsEqual(sessByID[id].Cwd, defaultCwd) {
			t.Fatalf("expected %s to be No Project with default workspace fallback %q, got %+v", id, defaultCwd, sessByID[id])
		}
	}
	if geminiPath != "" {
		for _, id := range []string{"s-app-gemini", "s-app-gemini-uri"} {
			if sessByID[id].ProjectID != "" || !config.PathsEqual(sessByID[id].Cwd, defaultCwd) {
				t.Fatalf("expected %s (.gemini) to be No Project with safe fallback %q, got %+v", id, defaultCwd, sessByID[id])
			}
		}
	}
	// CLI session MUST have pool = appdir:antigravity-cli and its discovered project_id!
	if sessByID["s-cli-1"].Pool != acp.PoolForAppDataDir("antigravity-cli") || sessByID["s-cli-1"].ProjectID == "" {
		t.Fatalf("unexpected CLI session metadata: %+v", sessByID["s-cli-1"])
	}

	// 3. Activate BOTH an antigravity session and an antigravity-cli session -> both route to their owning pool!
	for _, id := range []string{"s-app-2", "s-cli-1"} {
		rAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+id+"/activate", token, strings.NewReader(`{}`), "application/json")
		rawAct, _ := io.ReadAll(rAct.Body)
		_ = rAct.Body.Close()
		if rAct.StatusCode != http.StatusOK {
			t.Fatalf("POST /sessions/%s/activate failed (%d): %s", id, rAct.StatusCode, string(rawAct))
		}
	}
}

func TestAutoDiscoverDisabledPreservesStrictWhitelist(t *testing.T) {
	base := t.TempDir()
	wsAllowed := filepath.Join(base, "allowed-repo")
	wsUnconfigured := filepath.Join(base, "unconfigured-repo")
	for _, d := range []string{wsAllowed, wsUnconfigured} {
		if err := os.MkdirAll(d, 0755); err != nil {
			t.Fatal(err)
		}
	}

	specs := []discoveryMockSession{
		{SessionID: "s-allowed-uri", Cwd: toACPURIStylePath(wsAllowed), Title: "Allowed URI Session", UpdatedAt: "2026-12-01T11:00:00Z"},
		{SessionID: "s-unconfigured", Cwd: wsUnconfigured, Title: "Must Be Filtered", UpdatedAt: "2026-12-01T11:01:00Z"},
		{SessionID: "s-empty", Cwd: "", Title: "Empty Must Be Filtered", UpdatedAt: "2026-12-01T11:02:00Z"},
	}

	ts, _, token, _, _ := setupDiscoveryTestServer(
		t,
		false, // auto_discover_workspaces = false (hardened remote server mode)
		[]config.ProjectConfig{{ID: "allowed", Name: "Allowed", Path: wsAllowed}},
		nil,
		specs,
		0,
	)

	rSess := doReq(t, "GET", ts.URL+"/api/v1/sessions?sync=true", token, nil, "")
	rawSess, _ := io.ReadAll(rSess.Body)
	_ = rSess.Body.Close()
	if rSess.StatusCode != http.StatusOK {
		t.Fatalf("GET /sessions status=%d: %s", rSess.StatusCode, string(rawSess))
	}
	var sessResp struct {
		Sessions []store.Session `json:"sessions"`
	}
	if err := json.Unmarshal(rawSess, &sessResp); err != nil {
		t.Fatal(err)
	}
	if len(sessResp.Sessions) != 1 || sessResp.Sessions[0].SessionID != "s-allowed-uri" || sessResp.Sessions[0].ProjectID != "allowed" {
		t.Fatalf("expected only whitelisted session s-allowed-uri, got %+v", sessResp.Sessions)
	}

	rProj := doReq(t, "GET", ts.URL+"/api/v1/projects", token, nil, "")
	rawProj, _ := io.ReadAll(rProj.Body)
	_ = rProj.Body.Close()
	var projResp struct {
		Projects []struct {
			ID string `json:"id"`
		} `json:"projects"`
	}
	_ = json.Unmarshal(rawProj, &projResp)
	if len(projResp.Projects) != 1 || projResp.Projects[0].ID != "allowed" {
		t.Fatalf("expected strict whitelist to keep only 1 project, got %+v", projResp.Projects)
	}
}

func TestBackgroundSyncBroadcastsSyncSnapshotOverWebSocket(t *testing.T) {
	base := t.TempDir()
	wsDir := filepath.Join(base, "ws-broadcast-proj")
	if err := os.MkdirAll(wsDir, 0755); err != nil {
		t.Fatal(err)
	}

	specs := []discoveryMockSession{
		{SessionID: "s-ws-1", Cwd: wsDir, Title: "Delayed Sync Session", UpdatedAt: "2026-12-01T12:00:00Z"},
	}

	// Delay sync by 450ms so our WS client connects BEFORE initial sync completes and sees the broadcast snapshot.
	ts, _, token, _, _ := setupDiscoveryTestServer(t, true, nil, nil, specs, 450)

	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/api/v1/ws"
	wsCtx, wsCancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer wsCancel()
	conn, _, err := websocket.Dial(wsCtx, wsURL, &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": []string{"Bearer " + token}},
	})
	if err != nil {
		t.Fatalf("WS dial failed: %v", err)
	}
	defer conn.CloseNow()

	foundDiscovered := false
	for i := 0; i < 6; i++ {
		_, data, err := conn.Read(wsCtx)
		if err != nil {
			t.Fatalf("WS read frame %d failed: %v", i, err)
		}
		var ev store.Event
		if err := json.Unmarshal(data, &ev); err != nil {
			continue
		}
		if ev.Type != "sync.snapshot" {
			continue
		}
		var snap SyncSnapshotPayload
		if err := json.Unmarshal(ev.Payload, &snap); err != nil {
			continue
		}
		for _, s := range snap.SessionsSummary {
			if s.SessionID == "s-ws-1" && s.ProjectID != "" {
				foundDiscovered = true
				break
			}
		}
		if foundDiscovered {
			break
		}
	}
	if !foundDiscovered {
		t.Fatalf("expected WS client to receive sync.snapshot containing discovered session s-ws-1")
	}
}

func TestProjectlessACPSessionsUsingProcessCwdMapToNoProject(t *testing.T) {
	base := t.TempDir()
	realWorkspace := filepath.Join(base, "real-repo")
	if err := os.MkdirAll(realWorkspace, 0755); err != nil {
		t.Fatal(err)
	}

	// Simulate real `agy.exe acp --app-data-dir antigravity`: projectless Antigravity App sessions
	// report the ACP process's own os.Getwd() as `cwd`. Because Server passes DefaultWorkspaceDir()
	// as PoolManager.DefaultCwd, these sessions MUST map to No Project (`project_id: ""`) instead of
	// falsely auto-registering the bridge's launch directory!
	specs := []discoveryMockSession{
		{SessionID: "s-proj-real", Cwd: toACPURIStylePath(realWorkspace), Title: "Real Repo Session", UpdatedAt: "2026-12-01T13:00:00Z"},
		{SessionID: "s-projectless-1", Cwd: "__PROCESS_WD__", Title: "Projectless App Chat 1", UpdatedAt: "2026-12-01T13:01:00Z"},
		{SessionID: "s-projectless-2", Cwd: "__PROCESS_WD__", Title: "Projectless App Chat 2", UpdatedAt: "2026-12-01T13:02:00Z"},
	}

	ts, _, token, _, defaultCwd := setupDiscoveryTestServer(t, true, nil, nil, specs, 0)

	rProj := doReq(t, "GET", ts.URL+"/api/v1/projects", token, nil, "")
	rawProj, _ := io.ReadAll(rProj.Body)
	_ = rProj.Body.Close()
	if rProj.StatusCode != http.StatusOK {
		t.Fatalf("GET /projects status=%d: %s", rProj.StatusCode, string(rawProj))
	}
	var projResp struct {
		Projects []struct {
			ID   string `json:"id"`
			Path string `json:"path"`
		} `json:"projects"`
	}
	if err := json.Unmarshal(rawProj, &projResp); err != nil {
		t.Fatal(err)
	}
	if len(projResp.Projects) != 1 || !config.PathsEqual(projResp.Projects[0].Path, realWorkspace) {
		t.Fatalf("expected only real-repo to be discovered (never default_cwd or launch dir), got %+v", projResp.Projects)
	}

	rSess := doReq(t, "GET", ts.URL+"/api/v1/sessions", token, nil, "")
	rawSess, _ := io.ReadAll(rSess.Body)
	_ = rSess.Body.Close()
	if rSess.StatusCode != http.StatusOK {
		t.Fatalf("GET /sessions status=%d: %s", rSess.StatusCode, string(rawSess))
	}
	var sessResp struct {
		Sessions []store.Session `json:"sessions"`
	}
	if err := json.Unmarshal(rawSess, &sessResp); err != nil {
		t.Fatal(err)
	}
	byID := map[string]store.Session{}
	for _, s := range sessResp.Sessions {
		byID[s.SessionID] = s
	}
	if byID["s-proj-real"].ProjectID != projResp.Projects[0].ID {
		t.Fatalf("expected s-proj-real under %q, got %+v", projResp.Projects[0].ID, byID["s-proj-real"])
	}
	for _, id := range []string{"s-projectless-1", "s-projectless-2"} {
		if byID[id].ProjectID != "" || !config.PathsEqual(byID[id].Cwd, defaultCwd) {
			t.Fatalf("expected %s to map to No Project with default_cwd %q, got %+v", id, defaultCwd, byID[id])
		}
	}
}
