package server

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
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
	"agy-bridge/internal/ecosystem"
	"agy-bridge/internal/pairing"
	"agy-bridge/internal/store"
	"agy-bridge/internal/sysproxy"
)

// TestHelperUpgradeMockACP supports additionalDirectories echo, available_commands_update emission,
// and slow turns controlled via a release file for testing smart active-turn deferred proxy reloads.
func TestHelperUpgradeMockACP(t *testing.T) {
	if os.Getenv("GO_WANT_UPGRADE_MOCK_ACP") != "1" {
		return
	}
	releaseFile := os.Getenv("MOCK_UPGRADE_RELEASE_FILE")
	dirsLog := os.Getenv("MOCK_UPGRADE_DIRS_LOG")

	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 4*1024*1024)

	var outMu sync.Mutex
	send := func(v any) {
		b, _ := json.Marshal(v)
		outMu.Lock()
		fmt.Fprintln(os.Stdout, string(b))
		outMu.Unlock()
	}

	seq := 0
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
					"agentInfo":       map[string]any{"name": "UpgradeMockACP", "version": "1.5.21-mock"},
					"agentCapabilities": map[string]any{
						"loadSession":        true,
						"promptCapabilities": map[string]any{"image": true, "embeddedContext": true},
					},
				},
			})

		case "session/list":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{"sessions": []any{}}})

		case "session/new":
			seq++
			sid := fmt.Sprintf("upg-sess-%d-%d", os.Getpid(), seq)
			var p struct {
				Cwd                   string   `json:"cwd"`
				AdditionalDirectories []string `json:"additionalDirectories"`
			}
			_ = json.Unmarshal(env.Params, &p)
			if dirsLog != "" && len(p.AdditionalDirectories) > 0 {
				b, _ := json.Marshal(p.AdditionalDirectories)
				_ = os.WriteFile(dirsLog, b, 0600)
			}
			// Emit available_commands_update right alongside session/new
			send(map[string]any{
				"jsonrpc": "2.0",
				"method":  "session/update",
				"params": map[string]any{
					"sessionId": sid,
					"update": map[string]any{
						"sessionUpdate": "available_commands_update",
						"availableCommands": []map[string]any{
							{"name": "compact", "description": "Compact context window"},
							{"name": "/plan", "description": "Switch to plan mode"},
							{"name": "swarm", "description": "Start a multi-agent swarm"},
						},
					},
				},
			})
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId":     sid,
					"configOptions": []any{},
					"modes": map[string]any{
						"currentModeId":  "default",
						"availableModes": []map[string]any{{"id": "default", "name": "Default"}},
					},
				},
			})

		case "session/load", "session/resume":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			send(map[string]any{
				"jsonrpc": "2.0",
				"id":      env.ID,
				"result": map[string]any{
					"sessionId":     p.SessionID,
					"configOptions": []any{},
					"modes":         map[string]any{"currentModeId": "default", "availableModes": []any{}},
				},
			})

		case "session/prompt":
			var p struct {
				SessionID string `json:"sessionId"`
			}
			_ = json.Unmarshal(env.Params, &p)
			reqID := env.ID
			go func() {
				if releaseFile != "" {
					deadline := time.Now().Add(5 * time.Second)
					for time.Now().Before(deadline) {
						if _, err := os.Stat(releaseFile); err == nil {
							break
						}
						time.Sleep(20 * time.Millisecond)
					}
				}
				send(map[string]any{
					"jsonrpc": "2.0",
					"method":  "session/update",
					"params": map[string]any{
						"sessionId": p.SessionID,
						"update": map[string]any{
							"sessionUpdate": "agent_message_chunk",
							"content":       map[string]any{"type": "text", "text": "upgrade-ok"},
						},
					},
				})
				send(map[string]any{
					"jsonrpc": "2.0",
					"id":      reqID,
					"result":  map[string]any{"stopReason": "end_turn"},
				})
			}()

		case "session/cancel":
			// No-op notification
		case "session/close":
			send(map[string]any{"jsonrpc": "2.0", "id": env.ID, "result": map[string]any{}})
		}
	}
	os.Exit(0)
}

func setupUpgradeTestServer(t *testing.T, releaseFile, dirsLog string) (*httptest.Server, *Server, string, string, *[][]string, *sync.Mutex) {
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

	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "win-bridge-test",
			Listen:      "100.64.9.9:8787",
			LocalListen: "127.0.0.1:8788",
			TokenSHA256: tokHash,
		},
		Proxy: config.ProxyConfig{
			Mode: sysproxy.ModeSystem,
		},
		Agy: config.AgyConfig{
			BinaryPath: "agy",
		},
		Storage: config.StorageConfig{
			DataDir:            filepath.Join(tmp, "data"),
			UploadDir:          filepath.Join(tmp, "uploads"),
			MaxUploadMB:        5,
			AttachmentTTLHours: 168,
		},
		Projects: []config.ProjectConfig{
			{ID: "demo", Name: "Demo", Path: projDir},
		},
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

	proxyMgr, err := sysproxy.NewManager(
		sysproxy.Config{Mode: sysproxy.ModeSystem},
		sysproxy.WithSystemDetector(func() (sysproxy.EffectiveProxy, error) {
			return sysproxy.EffectiveProxy{
				HTTPProxy:  "http://127.0.0.1:7897",
				HTTPSProxy: "http://127.0.0.1:7897",
				AllProxy:   "http://127.0.0.1:7897",
				NoProxy:    "localhost,127.0.0.1,::1",
				Enabled:    true,
				Source:     "wininet_registry",
			}, nil
		}),
	)
	if err != nil {
		t.Fatal(err)
	}

	ecoSvc := ecosystem.NewService("agy", nil)
	ecoSvc.SetRunner(func(ctx context.Context, args []string) ([]byte, []byte, int, error) {
		if len(args) >= 2 && args[0] == "mcp" && args[1] == "list" {
			return []byte("NAME TYPE STATUS COMMAND/URL\nchrome-devtools stdio enabled npx -y chrome-devtools-mcp@latest\n"), nil, 0, nil
		}
		if len(args) >= 2 && args[0] == "plugin" && args[1] == "list" {
			return []byte(`[{"name":"gdrive","enabled":true,"version":"0.0.11","source":"antigravity-plugins-official","path":"C:\\Users\\Test\\.gemini\\config\\plugins\\gdrive"}]`), nil, 0, nil
		}
		if len(args) >= 1 && args[0] == "agents" {
			return []byte("NAME  SOURCE  DESCRIPTION\nreviewer  builtin  Reviews diffs\n"), nil, 0, nil
		}
		return []byte("ok\n"), nil, 0, nil
	})

	var (
		spawnMu   sync.Mutex
		spawnEnvs [][]string
	)
	srv := New(Options{
		Config:           cfg,
		ConfigPath:       cfgPath,
		Store:            st,
		ProxyManager:     proxyMgr,
		Ecosystem:        ecoSvc,
		RemoteListenAddr: "100.64.9.9:8787",
		LocalListenAddr:  "127.0.0.1:8788",
		ProcessFactory: func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
			spawnMu.Lock()
			spawnEnvs = append(spawnEnvs, append([]string(nil), opts.Env...))
			spawnMu.Unlock()
			cmd := exec.Command(os.Args[0], "-test.run=TestHelperUpgradeMockACP")
			cmd.Env = append(os.Environ(),
				"GO_WANT_UPGRADE_MOCK_ACP=1",
				"MOCK_UPGRADE_RELEASE_FILE="+releaseFile,
				"MOCK_UPGRADE_DIRS_LOG="+dirsLog,
			)
			return acp.StartProcessRPC(cmd, opts)
		},
	})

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
	return ts, srv, rawTok, cfgPath, &spawnEnvs, &spawnMu
}

func TestInfoAdditiveFieldsDynamicProjectsAndGeminiBlock(t *testing.T) {
	ts, _, token, cfgPath, _, _ := setupUpgradeTestServer(t, "", "")

	// 1. GET /api/v1/info includes backward-compatible + new fields
	rInfo := doReq(t, "GET", ts.URL+"/api/v1/info", token, nil, "")
	rawInfo, _ := io.ReadAll(rInfo.Body)
	_ = rInfo.Body.Close()
	if rInfo.StatusCode != http.StatusOK {
		t.Fatalf("GET /info status=%d: %s", rInfo.StatusCode, string(rawInfo))
	}
	var info map[string]any
	if err := json.Unmarshal(rawInfo, &info); err != nil {
		t.Fatal(err)
	}
	if info["platform"] != runtime.GOOS || info["local_listen"] != "127.0.0.1:8788" || info["remote_listen"] != "100.64.9.9:8787" {
		t.Fatalf("unexpected additive info fields: %+v", info)
	}
	proxyMap, ok := info["proxy"].(map[string]any)
	if !ok || proxyMap["effective_url"] != "http://127.0.0.1:7897" {
		t.Fatalf("unexpected info.proxy: %+v", info["proxy"])
	}

	// 2. POST /api/v1/projects rejects ~/.gemini with 403 FORBIDDEN_PATH
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		geminiPath := filepath.Join(home, ".gemini")
		body, _ := json.Marshal(map[string]string{"path": geminiPath})
		rGem := doReq(t, "POST", ts.URL+"/api/v1/projects", token, strings.NewReader(string(body)), "application/json")
		rawGem, _ := io.ReadAll(rGem.Body)
		_ = rGem.Body.Close()
		if rGem.StatusCode != http.StatusForbidden || !strings.Contains(string(rawGem), CodeForbiddenPath) {
			t.Fatalf("expected 403 FORBIDDEN_PATH for .gemini, got %d: %s", rGem.StatusCode, string(rawGem))
		}
	}

	// 3. POST /api/v1/projects creates & persists new project
	newDir := filepath.Join(t.TempDir(), "My Workspace")
	if err := os.MkdirAll(newDir, 0755); err != nil {
		t.Fatal(err)
	}
	sentinelFile := filepath.Join(newDir, "keep-me.txt")
	if err := os.WriteFile(sentinelFile, []byte("precious"), 0644); err != nil {
		t.Fatal(err)
	}
	createBody, _ := json.Marshal(map[string]string{"path": newDir, "name": "My Workspace"})
	rCreate := doReq(t, "POST", ts.URL+"/api/v1/projects", token, strings.NewReader(string(createBody)), "application/json")
	rawCreate, _ := io.ReadAll(rCreate.Body)
	_ = rCreate.Body.Close()
	if rCreate.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 create project, got %d: %s", rCreate.StatusCode, string(rawCreate))
	}
	var createResp struct {
		Project struct {
			ID   string `json:"id"`
			Name string `json:"name"`
			Path string `json:"path"`
		} `json:"project"`
	}
	if err := json.Unmarshal(rawCreate, &createResp); err != nil {
		t.Fatal(err)
	}
	if createResp.Project.ID != "my-workspace" || createResp.Project.Name != "My Workspace" {
		t.Fatalf("unexpected created project: %+v", createResp.Project)
	}

	// Duplicate path rejected with 409 CONFLICT
	rDup := doReq(t, "POST", ts.URL+"/api/v1/projects", token, strings.NewReader(string(createBody)), "application/json")
	_ = rDup.Body.Close()
	if rDup.StatusCode != http.StatusConflict {
		t.Fatalf("expected 409 duplicate project path, got %d", rDup.StatusCode)
	}

	// Verify persisted to config.yaml
	reloadedCfg, err := config.Load(cfgPath, config.LoadOptions{SkipPermCheck: true})
	if err != nil {
		t.Fatalf("reload config.yaml failed: %v", err)
	}
	if _, ok := reloadedCfg.ProjectByID("my-workspace"); !ok {
		t.Fatalf("created project was not persisted to config.yaml")
	}

	// 4. DELETE /api/v1/projects/{pid} removes from config, NEVER deletes files on disk!
	rDel := doReq(t, "DELETE", ts.URL+"/api/v1/projects/my-workspace", token, nil, "")
	rawDel, _ := io.ReadAll(rDel.Body)
	_ = rDel.Body.Close()
	if rDel.StatusCode != http.StatusOK || !strings.Contains(string(rawDel), `"deleted":true`) {
		t.Fatalf("expected 200 delete project, got %d: %s", rDel.StatusCode, string(rawDel))
	}
	if _, err := os.Stat(sentinelFile); err != nil {
		t.Fatalf("DELETE /projects MUST NEVER delete files on disk: %v", err)
	}
	reloadedCfg2, err := config.Load(cfgPath, config.LoadOptions{SkipPermCheck: true})
	if err != nil {
		t.Fatal(err)
	}
	if _, ok := reloadedCfg2.ProjectByID("my-workspace"); ok {
		t.Fatalf("deleted project still present in config.yaml")
	}
}

func TestMultiDirSessionsSlashCommandsAndPairingRotate(t *testing.T) {
	dirsLog := filepath.Join(t.TempDir(), "dirs.json")
	ts, _, token, cfgPath, _, _ := setupUpgradeTestServer(t, "", dirsLog)

	// Connect WS client to verify `available_commands` broadcast.
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/api/v1/ws"
	wsCtx, wsCancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer wsCancel()
	conn, _, err := websocket.Dial(wsCtx, wsURL, &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": []string{"Bearer " + token}},
	})
	if err != nil {
		t.Fatalf("ws dial failed: %v", err)
	}
	defer conn.CloseNow()
	// Drain initial sync.snapshot
	_, _, _ = conn.Read(wsCtx)

	// Reject .gemini in additional_dirs with 403 FORBIDDEN_PATH
	if home, err := os.UserHomeDir(); err == nil && home != "" {
		badBody, _ := json.Marshal(map[string]any{
			"project_id":      "demo",
			"additional_dirs": []string{filepath.Join(home, ".gemini")},
		})
		rBad := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(string(badBody)), "application/json")
		_ = rBad.Body.Close()
		if rBad.StatusCode != http.StatusForbidden {
			t.Fatalf("expected 403 for .gemini in additional_dirs, got %d", rBad.StatusCode)
		}
	}

	// Valid additional_dirs forwarded to ACP session/new
	extraDir := t.TempDir()
	goodBody, _ := json.Marshal(map[string]any{
		"project_id":      "demo",
		"additional_dirs": []string{extraDir},
	})
	rSess := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(string(goodBody)), "application/json")
	rawSess, _ := io.ReadAll(rSess.Body)
	_ = rSess.Body.Close()
	if rSess.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 create session with additional_dirs, got %d: %s", rSess.StatusCode, string(rawSess))
	}
	var sessResp struct {
		SessionID string `json:"session_id"`
	}
	_ = json.Unmarshal(rawSess, &sessResp)

	// Confirm mock ACP received additionalDirectories
	loggedBytes, err := os.ReadFile(dirsLog)
	if err != nil {
		t.Fatalf("expected mock ACP to log additionalDirectories: %v", err)
	}
	var loggedDirs []string
	if err := json.Unmarshal(loggedBytes, &loggedDirs); err != nil || len(loggedDirs) != 1 || !config.PathsEqual(loggedDirs[0], extraDir) {
		t.Fatalf("unexpected additionalDirectories sent to ACP: %v (want %s)", loggedDirs, extraDir)
	}

	// Confirm WS received `available_commands` update
	foundWSCommands := false
	for i := 0; i < 5; i++ {
		_, data, rerr := conn.Read(wsCtx)
		if rerr != nil {
			break
		}
		if strings.Contains(string(data), `"kind":"available_commands"`) && strings.Contains(string(data), `"compact"`) {
			foundWSCommands = true
			break
		}
	}
	if !foundWSCommands {
		t.Fatalf("expected WS session.update with kind=available_commands")
	}

	// GET /api/v1/sessions/{id}/commands
	rCmds := doReq(t, "GET", ts.URL+"/api/v1/sessions/"+sessResp.SessionID+"/commands", token, nil, "")
	rawCmds, _ := io.ReadAll(rCmds.Body)
	_ = rCmds.Body.Close()
	if rCmds.StatusCode != http.StatusOK {
		t.Fatalf("GET /commands failed: %d %s", rCmds.StatusCode, string(rawCmds))
	}
	var cmdsResp struct {
		Commands []acp.AvailableCommand `json:"commands"`
	}
	_ = json.Unmarshal(rawCmds, &cmdsResp)
	if len(cmdsResp.Commands) != 3 || cmdsResp.Commands[0].Name != "compact" || cmdsResp.Commands[1].Name != "plan" {
		t.Fatalf("unexpected commands response: %+v", cmdsResp.Commands)
	}

	// POST /api/v1/sessions/{id}/activate includes available_commands
	rAct := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sessResp.SessionID+"/activate", token, strings.NewReader(`{}`), "application/json")
	rawAct, _ := io.ReadAll(rAct.Body)
	_ = rAct.Body.Close()
	if rAct.StatusCode != http.StatusOK || !strings.Contains(string(rawAct), `"available_commands"`) {
		t.Fatalf("expected available_commands in activate response, got %d: %s", rAct.StatusCode, string(rawAct))
	}

	// GET /api/v1/pairing
	rPair := doReq(t, "GET", ts.URL+"/api/v1/pairing", token, nil, "")
	rawPair, _ := io.ReadAll(rPair.Body)
	_ = rPair.Body.Close()
	if rPair.StatusCode != http.StatusOK || !strings.Contains(string(rawPair), `"http://100.64.9.9:8787"`) {
		t.Fatalf("unexpected GET /pairing: %d %s", rPair.StatusCode, string(rawPair))
	}

	// POST /api/v1/pairing/rotate rotates live token & persists SHA-256 to config.yaml
	rRot := doReq(t, "POST", ts.URL+"/api/v1/pairing/rotate", token, nil, "")
	rawRot, _ := io.ReadAll(rRot.Body)
	_ = rRot.Body.Close()
	if rRot.StatusCode != http.StatusOK {
		t.Fatalf("POST /pairing/rotate failed: %d %s", rRot.StatusCode, string(rawRot))
	}
	var rotResp struct {
		RawToken   string `json:"raw_token"`
		SHA256     string `json:"sha256"`
		PairingURI string `json:"pairing_uri"`
		URL        string `json:"url"`
		ServerName string `json:"server_name"`
	}
	_ = json.Unmarshal(rawRot, &rotResp)
	parsed, err := pairing.ParseURI(rotResp.PairingURI)
	if err != nil || parsed.Token != rotResp.RawToken || parsed.Name != "win-bridge-test" {
		t.Fatalf("invalid rotated pairing_uri %q: err=%v parsed=%+v", rotResp.PairingURI, err, parsed)
	}

	// Old token must now be rejected with 401; new token succeeds with 200!
	rOld := doReq(t, "GET", ts.URL+"/api/v1/info", token, nil, "")
	_ = rOld.Body.Close()
	if rOld.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected old token 401 after rotation, got %d", rOld.StatusCode)
	}
	rNew := doReq(t, "GET", ts.URL+"/api/v1/info", rotResp.RawToken, nil, "")
	_ = rNew.Body.Close()
	if rNew.StatusCode != http.StatusOK {
		t.Fatalf("expected new rotated token 200, got %d", rNew.StatusCode)
	}
	savedCfg, err := config.Load(cfgPath, config.LoadOptions{SkipPermCheck: true})
	if err != nil || savedCfg.Server.TokenSHA256 != rotResp.SHA256 {
		t.Fatalf("rotated SHA-256 not persisted cleanly: err=%v saved=%q want=%q", err, savedCfg.Server.TokenSHA256, rotResp.SHA256)
	}
}

func TestSmartProxyReloadIdleVsActiveTurnAndForce(t *testing.T) {
	releaseFile := filepath.Join(t.TempDir(), "release.flag")
	ts, _, token, _, spawnEnvs, spawnMu := setupUpgradeTestServer(t, releaseFile, "")

	// Connect WS to capture `proxy.updated` events
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/api/v1/ws"
	wsCtx, wsCancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer wsCancel()
	conn, _, err := websocket.Dial(wsCtx, wsURL, &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": []string{"Bearer " + token}},
	})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	_, _, _ = conn.Read(wsCtx) // snapshot

	wsEvents := make(chan string, 32)
	go func() {
		for {
			_, data, rerr := conn.Read(wsCtx)
			if rerr != nil {
				return
			}
			wsEvents <- string(data)
		}
	}()

	// 1. Idle PUT /api/v1/system/proxy -> switches to manual immediately (reload_pending=false) and restarts pool.
	rPut := doReq(t, "PUT", ts.URL+"/api/v1/system/proxy", token,
		strings.NewReader(`{"mode":"manual","manual_url":"http://127.0.0.1:9999","manual_no_proxy":"10.*"}`), "application/json")
	rawPut, _ := io.ReadAll(rPut.Body)
	_ = rPut.Body.Close()
	if rPut.StatusCode != http.StatusOK {
		t.Fatalf("PUT /system/proxy failed: %d %s", rPut.StatusCode, string(rawPut))
	}
	var st1 sysproxy.Status
	_ = json.Unmarshal(rawPut, &st1)
	if st1.Mode != sysproxy.ModeManual || st1.EffectiveURL != "http://127.0.0.1:9999" || st1.ReloadPending {
		t.Fatalf("expected immediate idle reload, got %+v", st1)
	}

	// Wait for background ACP pool restart and verify spawned env contains new proxy!
	deadline := time.Now().Add(4 * time.Second)
	sawNewProxy := false
	for time.Now().Before(deadline) {
		spawnMu.Lock()
		n := len(*spawnEnvs)
		var lastEnv []string
		if n >= 2 {
			lastEnv = (*spawnEnvs)[n-1]
		}
		spawnMu.Unlock()
		for _, kv := range lastEnv {
			if kv == "HTTPS_PROXY=http://127.0.0.1:9999" {
				sawNewProxy = true
				break
			}
		}
		if sawNewProxy {
			break
		}
		time.Sleep(30 * time.Millisecond)
	}
	if !sawNewProxy {
		t.Fatalf("expected ACP pool to respawn with HTTPS_PROXY=http://127.0.0.1:9999")
	}

	// 2. Start a long-running turn (blocked on releaseFile).
	rCreate := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"demo"}`), "application/json")
	if rCreate.StatusCode != http.StatusCreated {
		rawCreate, _ := io.ReadAll(rCreate.Body)
		_ = rCreate.Body.Close()
		t.Fatalf("expected 201 create session after proxy reload, got %d %s", rCreate.StatusCode, string(rawCreate))
	}
	var sessResp struct {
		SessionID string `json:"session_id"`
	}
	_ = json.NewDecoder(rCreate.Body).Decode(&sessResp)
	_ = rCreate.Body.Close()

	rPrompt := doReq(t, "POST", ts.URL+"/api/v1/sessions/"+sessResp.SessionID+"/prompt", token,
		strings.NewReader(`{"text":"slow task"}`), "application/json")
	_ = rPrompt.Body.Close()
	if rPrompt.StatusCode != http.StatusAccepted {
		t.Fatalf("expected 202 prompt, got %d", rPrompt.StatusCode)
	}

	// 3. While turn is active, PUT proxy to direct -> MUST defer reload (reload_pending=true) & emit WS proxy.updated!
	rPut2 := doReq(t, "PUT", ts.URL+"/api/v1/system/proxy", token,
		strings.NewReader(`{"mode":"direct"}`), "application/json")
	rawPut2, _ := io.ReadAll(rPut2.Body)
	_ = rPut2.Body.Close()
	var st2 sysproxy.Status
	_ = json.Unmarshal(rawPut2, &st2)
	if !st2.ReloadPending || st2.ActiveTurns != 1 || st2.Mode != sysproxy.ModeDirect {
		t.Fatalf("expected deferred reload during active turn, got %+v", st2)
	}

	// Release active turn -> bridge should auto-reload once active_turns drops to 0!
	if err := os.WriteFile(releaseFile, []byte("go"), 0600); err != nil {
		t.Fatal(err)
	}
	cleared := false
	deadline = time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		rGet := doReq(t, "GET", ts.URL+"/api/v1/system/proxy", token, nil, "")
		var cur sysproxy.Status
		_ = json.NewDecoder(rGet.Body).Decode(&cur)
		_ = rGet.Body.Close()
		if !cur.ReloadPending && cur.ActiveTurns == 0 {
			cleared = true
			break
		}
		time.Sleep(40 * time.Millisecond)
	}
	if !cleared {
		t.Fatalf("expected reload_pending to auto-clear after active turn completed")
	}

	// Confirm WS received `proxy.updated` event
	sawWSProxy := false
	for len(wsEvents) > 0 {
		msg := <-wsEvents
		if strings.Contains(msg, `"type":"proxy.updated"`) {
			sawWSProxy = true
		}
	}
	if !sawWSProxy {
		t.Fatalf("expected WS proxy.updated broadcast")
	}

	// 4. Force reload endpoint works cleanly.
	rForce := doReq(t, "POST", ts.URL+"/api/v1/system/proxy/reload", token, strings.NewReader(`{"force":true}`), "application/json")
	rawForce, _ := io.ReadAll(rForce.Body)
	_ = rForce.Body.Close()
	if rForce.StatusCode != http.StatusOK || strings.Contains(string(rawForce), `"reload_pending":true`) {
		t.Fatalf("unexpected force reload response: %d %s", rForce.StatusCode, string(rawForce))
	}
}

func TestEcosystemEndpointsAndFlagInjectionRejection(t *testing.T) {
	ts, _, token, _, _, _ := setupUpgradeTestServer(t, "", "")

	// MCP list
	rMCP := doReq(t, "GET", ts.URL+"/api/v1/ecosystem/mcp", token, nil, "")
	rawMCP, _ := io.ReadAll(rMCP.Body)
	_ = rMCP.Body.Close()
	if rMCP.StatusCode != http.StatusOK || !strings.Contains(string(rawMCP), `"chrome-devtools"`) {
		t.Fatalf("unexpected GET /ecosystem/mcp: %d %s", rMCP.StatusCode, string(rawMCP))
	}

	// MCP add valid vs flag-injection
	rAdd := doReq(t, "POST", ts.URL+"/api/v1/ecosystem/mcp", token,
		strings.NewReader(`{"name":"my-fs","transport":"stdio","command":"npx","args":["-y","@mcp/fs","/tmp"]}`), "application/json")
	_ = rAdd.Body.Close()
	if rAdd.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 POST /ecosystem/mcp, got %d", rAdd.StatusCode)
	}
	rBadAdd := doReq(t, "POST", ts.URL+"/api/v1/ecosystem/mcp", token,
		strings.NewReader(`{"name":"--evil","transport":"stdio","command":"npx"}`), "application/json")
	_ = rBadAdd.Body.Close()
	if rBadAdd.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for flag-injected MCP name, got %d", rBadAdd.StatusCode)
	}

	// MCP enable / disable / remove
	for _, tc := range []struct {
		method, path string
	}{
		{"POST", "/api/v1/ecosystem/mcp/my-fs/enable"},
		{"POST", "/api/v1/ecosystem/mcp/my-fs/disable"},
		{"DELETE", "/api/v1/ecosystem/mcp/my-fs"},
	} {
		resp := doReq(t, tc.method, ts.URL+tc.path, token, nil, "")
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("%s %s expected 200, got %d", tc.method, tc.path, resp.StatusCode)
		}
	}

	// Plugins list (must NOT leak .gemini path!)
	rPlg := doReq(t, "GET", ts.URL+"/api/v1/ecosystem/plugins", token, nil, "")
	rawPlg, _ := io.ReadAll(rPlg.Body)
	_ = rPlg.Body.Close()
	if rPlg.StatusCode != http.StatusOK || !strings.Contains(string(rawPlg), `"gdrive"`) {
		t.Fatalf("unexpected GET /ecosystem/plugins: %d %s", rPlg.StatusCode, string(rawPlg))
	}
	if strings.Contains(strings.ToLower(string(rawPlg)), ".gemini") {
		t.Fatalf("ToS violation: GET /ecosystem/plugins leaked .gemini path: %s", string(rawPlg))
	}

	// Plugin install / enable / disable / uninstall & injection block
	rInst := doReq(t, "POST", ts.URL+"/api/v1/ecosystem/plugins/install", token,
		strings.NewReader(`{"target":"gdrive@antigravity-plugins-official"}`), "application/json")
	_ = rInst.Body.Close()
	if rInst.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 plugin install, got %d", rInst.StatusCode)
	}
	rBadInst := doReq(t, "POST", ts.URL+"/api/v1/ecosystem/plugins/install", token,
		strings.NewReader(`{"target":"--help"}`), "application/json")
	_ = rBadInst.Body.Close()
	if rBadInst.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for flag-injected plugin target, got %d", rBadInst.StatusCode)
	}
	for _, tc := range []struct {
		method, path string
	}{
		{"POST", "/api/v1/ecosystem/plugins/gdrive/enable"},
		{"POST", "/api/v1/ecosystem/plugins/gdrive/disable"},
		{"DELETE", "/api/v1/ecosystem/plugins/gdrive"},
	} {
		resp := doReq(t, tc.method, ts.URL+tc.path, token, nil, "")
		_ = resp.Body.Close()
		if resp.StatusCode != http.StatusOK {
			t.Fatalf("%s %s expected 200, got %d", tc.method, tc.path, resp.StatusCode)
		}
	}

	// Agents list
	rAg := doReq(t, "GET", ts.URL+"/api/v1/ecosystem/agents", token, nil, "")
	rawAg, _ := io.ReadAll(rAg.Body)
	_ = rAg.Body.Close()
	if rAg.StatusCode != http.StatusOK || !strings.Contains(string(rawAg), `"reviewer"`) {
		t.Fatalf("unexpected GET /ecosystem/agents: %d %s", rAg.StatusCode, string(rawAg))
	}
}

func TestPairingEndpointReturnsMultiReachableURLs(t *testing.T) {
	ts, srv, token, _, _, _ := setupUpgradeTestServer(t, "", "")
	srv.SetBoundAddresses("100.64.18.42:8787", "127.0.0.1:18787")
	srv.SetExtraBoundAddresses([]string{"192.168.1.50:8787", "100.64.18.42:8787"})

	resp := doReq(t, "GET", ts.URL+"/api/v1/pairing", token, nil, "")
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("GET /api/v1/pairing status = %d, want 200", resp.StatusCode)
	}

	var body struct {
		URL  string   `json:"url"`
		URLs []string `json:"urls"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&body); err != nil {
		t.Fatalf("decode pairing JSON: %v", err)
	}
	if body.URL != "http://100.64.18.42:8787" {
		t.Fatalf("url = %q, want http://100.64.18.42:8787", body.URL)
	}
	if len(body.URLs) != 2 || body.URLs[0] != "http://100.64.18.42:8787" || body.URLs[1] != "http://192.168.1.50:8787" {
		t.Fatalf("urls = %#v, want deduplicated Tailscale + LAN URLs", body.URLs)
	}
}
