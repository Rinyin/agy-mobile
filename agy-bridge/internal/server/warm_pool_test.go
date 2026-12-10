package server

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

func boolPtr(v bool) *bool { return &v }
func intPtr(v int) *int    { return &v }

type warmFakeNewReq struct {
	Pool           string
	Cwd            string
	AdditionalDirs []string
	SessionID      string
}

type warmFakeCloseReq struct {
	Pool       string
	Generation uint64
	Client     *acp.RPCClient
	SessionID  string
}

type warmFakeACP struct {
	mu               sync.Mutex
	seq              atomic.Int64
	spawnCount       map[string]int
	clients          map[string][]*io.PipeWriter
	newReqs          []warmFakeNewReq
	closedIDs        []string
	closedReqs       []warmFakeCloseReq
	listItems        []acp.SessionListItem
	initErrFn        func(pool string, spawnNum int) *acp.RPCError
	onNewFn          func(pool, cwd, sid string, additionalDirs []string, sendNotify func(string, any)) *acp.RPCError
	emitCmdsBeforeID bool
	closeDelay       time.Duration
	closeGate        <-chan struct{}
	closeErrFn       func(sid string) *acp.RPCError
}

func newWarmFakeACP() *warmFakeACP {
	return &warmFakeACP{
		spawnCount: make(map[string]int),
		clients:    make(map[string][]*io.PipeWriter),
	}
}

func (f *warmFakeACP) factory() acp.ProcessFactory {
	return func(pool string, opts acp.RPCOptions) (*acp.RPCClient, error) {
		serverIn, bridgeIn := io.Pipe()
		bridgeOut, serverOut := io.Pipe()

		f.mu.Lock()
		f.spawnCount[pool]++
		spawnNum := f.spawnCount[pool]
		f.clients[pool] = append(f.clients[pool], serverOut)
		f.mu.Unlock()

		var createdClient *acp.RPCClient
		var writeMu sync.Mutex
		send := func(v any) error {
			data, err := json.Marshal(v)
			if err != nil {
				return err
			}
			writeMu.Lock()
			defer writeMu.Unlock()
			_, err = serverOut.Write(append(data, '\n'))
			return err
		}
		sendNotify := func(method string, params any) {
			_ = send(map[string]any{
				"jsonrpc": "2.0",
				"method":  method,
				"params":  params,
			})
		}

		go func() {
			defer serverIn.Close()
			defer serverOut.Close()
			dec := json.NewDecoder(serverIn)
			for {
				var req struct {
					ID     json.RawMessage `json:"id"`
					Method string          `json:"method"`
					Params json.RawMessage `json:"params"`
				}
				if err := dec.Decode(&req); err != nil {
					return
				}
				if len(req.ID) == 0 {
					continue
				}
				go func(id json.RawMessage, method string, params json.RawMessage) {
					resp := map[string]any{"jsonrpc": "2.0", "id": id}
					switch method {
					case "initialize":
						f.mu.Lock()
						initFn := f.initErrFn
						f.mu.Unlock()
						if initFn != nil {
							if rpcErr := initFn(pool, spawnNum); rpcErr != nil {
								resp["error"] = rpcErr
								_ = send(resp)
								return
							}
						}
						resp["result"] = map[string]any{
							"protocolVersion": 1,
							"agentInfo":       map[string]any{"name": "WarmFakeACP", "version": "1.5.25-test"},
							"agentCapabilities": map[string]any{
								"loadSession": true,
							},
						}

					case "session/list":
						f.mu.Lock()
						items := append([]acp.SessionListItem(nil), f.listItems...)
						f.mu.Unlock()
						out := make([]map[string]any, 0, len(items))
						for _, it := range items {
							itemPool := it.Pool
							if itemPool == "" {
								itemPool = acp.PoolStandard
							}
							if itemPool != pool {
								continue
							}
							out = append(out, map[string]any{
								"sessionId": it.SessionID,
								"cwd":       it.Cwd,
								"title":     it.Title,
								"updatedAt": it.UpdatedAt.UTC().Format(time.RFC3339),
							})
						}
						resp["result"] = map[string]any{"sessions": out}

					case "session/new":
						var p struct {
							Cwd                   string   `json:"cwd"`
							AdditionalDirectories []string `json:"additionalDirectories"`
						}
						_ = json.Unmarshal(params, &p)
						sid := fmt.Sprintf("warm-fake-%s-%d", pool, f.seq.Add(1))
						f.mu.Lock()
						onNew := f.onNewFn
						emitCmds := f.emitCmdsBeforeID
						f.newReqs = append(f.newReqs, warmFakeNewReq{
							Pool:           pool,
							Cwd:            p.Cwd,
							AdditionalDirs: append([]string(nil), p.AdditionalDirectories...),
							SessionID:      sid,
						})
						f.mu.Unlock()

						if onNew != nil {
							if rpcErr := onNew(pool, p.Cwd, sid, p.AdditionalDirectories, sendNotify); rpcErr != nil {
								resp["error"] = rpcErr
								_ = send(resp)
								return
							}
						}
						f.mu.Lock()
						found := false
						for _, item := range f.listItems {
							if item.SessionID == sid {
								found = true
							}
						}
						if !found {
							f.listItems = append(f.listItems, acp.SessionListItem{SessionID: sid, Cwd: p.Cwd, Pool: pool, UpdatedAt: time.Now().UTC()})
						}
						f.mu.Unlock()
						if emitCmds {
							sendNotify("session/update", map[string]any{
								"sessionId": sid,
								"update": map[string]any{
									"sessionUpdate": "available_commands_update",
									"availableCommands": []map[string]any{
										{"name": "compact", "description": "Compact history"},
										{"name": "plan", "description": "Plan mode"},
									},
								},
							})
						}
						resp["result"] = map[string]any{
							"sessionId": sid,
							"configOptions": []map[string]any{
								{
									"id":           "model",
									"name":         "Model",
									"category":     "model",
									"currentValue": "model-default",
									"options": []map[string]any{
										{"value": "model-default", "name": "Default"},
										{"value": "model-fast", "name": "Fast"},
									},
								},
							},
							"modes": map[string]any{
								"currentModeId":  "default",
								"availableModes": []map[string]any{{"id": "default", "name": "Default"}},
							},
						}

					case "session/set_config_option":
						var p struct {
							ConfigID string `json:"configId"`
							Value    string `json:"value"`
						}
						_ = json.Unmarshal(params, &p)
						resp["result"] = map[string]any{
							"configOptions": []map[string]any{
								{
									"id":           p.ConfigID,
									"name":         p.ConfigID,
									"category":     p.ConfigID,
									"currentValue": p.Value,
									"options": []map[string]any{
										{"value": "model-default", "name": "Default"},
										{"value": "model-fast", "name": "Fast"},
									},
								},
							},
						}

					case "session/close":
						var p struct {
							SessionID string `json:"sessionId"`
						}
						_ = json.Unmarshal(params, &p)
						f.mu.Lock()
						delay := f.closeDelay
						gate := f.closeGate
						closeErrFn := f.closeErrFn
						f.closedIDs = append(f.closedIDs, p.SessionID)
						f.closedReqs = append(f.closedReqs, warmFakeCloseReq{Pool: pool, Generation: uint64(spawnNum), Client: createdClient, SessionID: p.SessionID})
						f.mu.Unlock()
						if gate != nil {
							<-gate
						}
						if delay > 0 {
							time.Sleep(delay)
						}
						if closeErrFn != nil {
							if rpcErr := closeErrFn(p.SessionID); rpcErr != nil {
								resp["error"] = rpcErr
								break
							}
						}
						resp["result"] = map[string]any{}

					default:
						resp["result"] = map[string]any{}
					}
					_ = send(resp)
				}(req.ID, req.Method, req.Params)
			}
		}()
		client := acp.NewPipeRPC(bridgeIn, bridgeOut, nil, opts)
		f.mu.Lock()
		createdClient = client
		f.mu.Unlock()
		return client, nil
	}
}

func (f *warmFakeACP) crashPool(pool string) {
	f.mu.Lock()
	writers := append([]*io.PipeWriter(nil), f.clients[pool]...)
	f.mu.Unlock()
	for _, w := range writers {
		_ = w.Close()
	}
}

func (f *warmFakeACP) getNewReqs() []warmFakeNewReq {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]warmFakeNewReq(nil), f.newReqs...)
}

func (f *warmFakeACP) getClosedIDs() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.closedIDs...)
}

func (f *warmFakeACP) getSpawnCount(pool string) int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.spawnCount[pool]
}

func setupWarmPoolTestEnv(t *testing.T, wp config.WarmPoolConfig, projectIDs []string, fake *warmFakeACP, seedDB func(*store.Store, map[string]string), autoStart bool) (*httptest.Server, *Server, string, map[string]string) {
	t.Helper()
	tmp := t.TempDir()
	dataDir := filepath.Join(tmp, "data")
	uploadDir := filepath.Join(tmp, "uploads")
	defaultCwd := filepath.Join(tmp, "default-ws")
	for _, d := range []string{dataDir, uploadDir, defaultCwd} {
		if err := os.MkdirAll(d, 0755); err != nil {
			t.Fatal(err)
		}
	}
	dirs := map[string]string{warmNoProjectID: defaultCwd}
	projects := make([]config.ProjectConfig, 0, len(projectIDs))
	for _, pid := range projectIDs {
		dir := filepath.Join(tmp, "proj-"+pid)
		if err := os.MkdirAll(dir, 0755); err != nil {
			t.Fatal(err)
		}
		dirs[pid] = dir
		projects = append(projects, config.ProjectConfig{ID: pid, Name: pid, Path: dir})
	}
	token, tokHash, err := config.GenerateToken()
	if err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{
		Server: config.ServerConfig{
			Name:        "warm-test",
			Listen:      "127.0.0.1:0",
			TokenSHA256: tokHash,
		},
		Agy: config.AgyConfig{
			DefaultCwd: defaultCwd,
			WarmPool:   wp,
		},
		Storage: config.StorageConfig{
			DataDir:            dataDir,
			UploadDir:          uploadDir,
			MaxUploadMB:        5,
			AttachmentTTLHours: 168,
		},
		Projects: projects,
	}
	st, err := store.Open(filepath.Join(dataDir, "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })
	if seedDB != nil {
		seedDB(st, dirs)
	}
	srv := New(Options{Config: cfg, Store: st, ProcessFactory: fake.factory()})
	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		ts.Close()
		srv.Shutdown()
	})
	if autoStart {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		if err := srv.StartACP(ctx); err != nil {
			t.Fatalf("StartACP failed: %v", err)
		}
	}
	return ts, srv, token, dirs
}

func waitWarmCond(t *testing.T, timeout time.Duration, desc string, fn func() bool) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if fn() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for: %s", desc)
}

func insertHistSession(t *testing.T, st *store.Store, id, projectID, cwd, parentID string, updatedAt time.Time) {
	t.Helper()
	err := st.UpsertSession(context.Background(), store.Session{
		SessionID:       id,
		ProjectID:       projectID,
		Cwd:             cwd,
		Pool:            store.PoolStandard,
		Status:          store.StatusIdle,
		ParentSessionID: parentID,
		CreatedAt:       updatedAt,
		UpdatedAt:       updatedAt,
	})
	if err != nil {
		t.Fatalf("UpsertSession(%s): %v", id, err)
	}
}

func targetPairs(targets []warmSeedTarget) []string {
	out := make([]string, len(targets))
	for i, tg := range targets {
		out[i] = tg.projectID + ":" + tg.role
	}
	return out
}

func TestWarmPoolStartupRecipe(t *testing.T) {
	fixedNow := time.Date(2026, 12, 10, 12, 0, 0, 0, time.UTC)

	t.Run("30d_window_and_dedup_most_active_equals_recent", func(t *testing.T) {
		fake := newWarmFakeACP()
		_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"alpha", "beta", "gamma"}, fake, func(st *store.Store, dirs map[string]string) {
			// gamma has 5 old sessions (>30d), must lose to alpha in 30d window.
			for i := 0; i < 5; i++ {
				insertHistSession(t, st, fmt.Sprintf("old-g-%d", i), "gamma", dirs["gamma"], "", fixedNow.AddDate(0, 0, -45-i))
			}
			// alpha has 2 recent sessions AND is most recent -> most_active=alpha, recent shifts to 2nd MRU beta.
			insertHistSession(t, st, "a-1", "alpha", dirs["alpha"], "", fixedNow.Add(-1*time.Hour))
			insertHistSession(t, st, "a-2", "alpha", dirs["alpha"], "", fixedNow.Add(-3*time.Hour))
			// beta has 1 recent session (2nd MRU), plus 4 child sessions that MUST be ignored.
			insertHistSession(t, st, "b-1", "beta", dirs["beta"], "", fixedNow.Add(-2*time.Hour))
			for i := 0; i < 4; i++ {
				insertHistSession(t, st, fmt.Sprintf("b-child-%d", i), "beta", dirs["beta"], "b-1", fixedNow.Add(-5*time.Minute))
			}
			// projectless sessions targeting default workspace must be skipped.
			for i := 0; i < 6; i++ {
				insertHistSession(t, st, fmt.Sprintf("none-%d", i), "", dirs[warmNoProjectID], "", fixedNow.Add(-1*time.Minute))
			}
		}, false)
		srv.warmPool.now = func() time.Time { return fixedNow }
		got := targetPairs(srv.warmPool.planStartupTargets())
		want := []string{"alpha:most_active", "beta:recent", "__none__:no_project"}
		if !slices.Equal(got, want) {
			t.Fatalf("got %v, want %v", got, want)
		}
	})

	t.Run("all_time_fallback_and_tie_breaks", func(t *testing.T) {
		fake := newWarmFakeACP()
		tsTie := fixedNow.AddDate(0, 0, -40)
		_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"bravo", "alpha", "charlie"}, fake, func(st *store.Store, dirs map[string]string) {
			insertHistSession(t, st, "b1", "bravo", dirs["bravo"], "", tsTie)
			insertHistSession(t, st, "a1", "alpha", dirs["alpha"], "", tsTie)
			insertHistSession(t, st, "c1", "charlie", dirs["charlie"], "", fixedNow.AddDate(0, 0, -50))
		}, false)
		srv.warmPool.now = func() time.Time { return fixedNow }
		got := targetPairs(srv.warmPool.planStartupTargets())
		// Equal count (1) and equal latest updated_at -> deterministic project_id ASC picks alpha, then bravo.
		want := []string{"alpha:most_active", "bravo:recent", "__none__:no_project"}
		if !slices.Equal(got, want) {
			t.Fatalf("got %v, want %v", got, want)
		}
	})

	t.Run("skips_missing_and_gemini_dirs_and_single_project_history", func(t *testing.T) {
		fake := newWarmFakeACP()
		_, srv, _, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"only", "missing"}, fake, func(st *store.Store, dirs map[string]string) {
			insertHistSession(t, st, "o1", "only", dirs["only"], "", fixedNow.Add(-1*time.Hour))
			insertHistSession(t, st, "m1", "missing", dirs["missing"], "", fixedNow.Add(-10*time.Minute))
			insertHistSession(t, st, "m2", "missing", dirs["missing"], "", fixedNow.Add(-5*time.Minute))
		}, false)
		_ = os.RemoveAll(dirs["missing"])
		home, _ := os.UserHomeDir()
		if home != "" {
			srv.cfg.Projects = append(srv.cfg.Projects, config.ProjectConfig{ID: "gem", Name: "gem", Path: filepath.Join(home, ".gemini")})
			insertHistSession(t, srv.store, "g1", "gem", filepath.Join(home, ".gemini"), "", fixedNow)
		}
		srv.warmPool.now = func() time.Time { return fixedNow }
		got := targetPairs(srv.warmPool.planStartupTargets())
		want := []string{"only:most_active", "only:recent", "__none__:no_project"}
		if !slices.Equal(got, want) {
			t.Fatalf("got %v, want %v", got, want)
		}
	})

	t.Run("zero_history_config_fallbacks", func(t *testing.T) {
		cases := []struct {
			projects []string
			want     []string
		}{
			{[]string{"p1", "p2", "p3"}, []string{"p1:most_active", "p2:recent", "__none__:no_project"}},
			{[]string{"p1"}, []string{"p1:most_active", "p1:recent", "__none__:no_project"}},
			{nil, []string{"__none__:most_active", "__none__:recent", "__none__:no_project"}},
		}
		for _, tc := range cases {
			fake := newWarmFakeACP()
			_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, tc.projects, fake, nil, false)
			got := targetPairs(srv.warmPool.planStartupTargets())
			if !slices.Equal(got, tc.want) {
				t.Fatalf("projects=%v: got %v, want %v", tc.projects, got, tc.want)
			}
		}
	})

	t.Run("custom_initial_idle_sizes", func(t *testing.T) {
		seed := func(st *store.Store, dirs map[string]string) {
			insertHistSession(t, st, "a1", "p1", dirs["p1"], "", fixedNow.Add(-1*time.Hour))
			insertHistSession(t, st, "a2", "p1", dirs["p1"], "", fixedNow.Add(-2*time.Hour))
			insertHistSession(t, st, "b1", "p2", dirs["p2"], "", fixedNow.Add(-3*time.Hour))
			insertHistSession(t, st, "c1", "p3", dirs["p3"], "", fixedNow.Add(-4*time.Hour))
		}
		for _, tc := range []struct {
			init int
			want []string
		}{
			{0, nil},
			{1, []string{"p1:recent"}},
			{2, []string{"p1:most_active", "__none__:no_project"}},
			{6, []string{"p1:most_active", "p2:recent", "__none__:no_project", "p3:recent", "p1:most_active", "__none__:no_project"}},
		} {
			fake := newWarmFakeACP()
			_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(tc.init), MinIdle: intPtr(0)}, []string{"p1", "p2", "p3"}, fake, seed, false)
			srv.warmPool.now = func() time.Time { return fixedNow }
			got := targetPairs(srv.warmPool.planStartupTargets())
			if !slices.Equal(got, tc.want) {
				t.Fatalf("initial_idle=%d: got %v, want %v", tc.init, got, tc.want)
			}
		}
	})
}

func TestWarmPoolWatermarkDrainAndRefill(t *testing.T) {
	fake := newWarmFakeACP()
	ts, srv, token, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"p1", "p2"}, fake, nil, true)

	waitWarmCond(t, 5*time.Second, "3 ready slots", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 3
	})
	if fake.getSpawnCount(acp.PoolSandbox) != 0 {
		t.Fatalf("expected sandbox pool lazy at startup, got spawnCount=%d", fake.getSpawnCount(acp.PoolSandbox))
	}
	if got := len(fake.getNewReqs()); got != 3 {
		t.Fatalf("expected 3 startup session/new calls, got %d", got)
	}

	create := func(pid string) {
		t.Helper()
		res := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(fmt.Sprintf(`{"project_id":%q}`, pid)), "application/json")
		defer res.Body.Close()
		if res.StatusCode != http.StatusCreated {
			body, _ := io.ReadAll(res.Body)
			t.Fatalf("create %s returned %d: %s", pid, res.StatusCode, body)
		}
	}

	// Drain 3 -> 2 (no refill)
	create("p1")
	snap := srv.warmPool.Snapshot()
	if snap.ReadyCount != 2 || snap.WarmingCount != 0 || snap.Hits != 1 {
		t.Fatalf("after claim 1 expected ready=2 warming=0 hits=1, got %+v", snap)
	}
	// Drain 2 -> 1 (no refill)
	create("p2")
	snap = srv.warmPool.Snapshot()
	if snap.ReadyCount != 1 || snap.WarmingCount != 0 || snap.Hits != 2 {
		t.Fatalf("after claim 2 expected ready=1 warming=0 hits=2, got %+v", snap)
	}
	if got := len(fake.getNewReqs()); got != 3 {
		t.Fatalf("expected no refill before dropping below min_idle=1, got %d creates", got)
	}
	// Drain 1 -> 0 -> refills exactly 1 slot for the just-requested projectless target.
	create("")
	waitWarmCond(t, 5*time.Second, "refill 1 ready slot", func() bool {
		s := srv.warmPool.Snapshot()
		return s.ReadyCount == 1 && s.WarmingCount == 0
	})
	snap = srv.warmPool.Snapshot()
	if snap.Hits != 3 || len(snap.Slots) != 1 || snap.Slots[0].Role != warmRoleRefill || snap.Slots[0].ProjectID != warmNoProjectID {
		t.Fatalf("unexpected post-refill snapshot: %+v", snap)
	}
}

func TestWarmPoolHintOverflowEvictionAndSandbox(t *testing.T) {
	fake := newWarmFakeACP()
	clockMu := sync.Mutex{}
	curTime := time.Date(2026, 12, 10, 12, 0, 0, 0, time.UTC)
	advance := func(d time.Duration) {
		clockMu.Lock()
		curTime = curTime.Add(d)
		clockMu.Unlock()
	}

	_, srv, _, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"p1", "p2", "p3", "p4", "p5", "p6"}, fake, nil, false)
	srv.warmPool.now = func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		return curTime
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatal(err)
	}
	waitWarmCond(t, 5*time.Second, "initial 3 ready", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 3
	})

	// hit_ready updates last_used_at.
	advance(10 * time.Second)
	beforeP2 := ""
	for _, sl := range srv.warmPool.Snapshot().Slots {
		if sl.ProjectID == "p2" {
			beforeP2 = sl.LastUsedAt
		}
	}
	if st := srv.warmPool.Hint(acp.PoolStandard, "p2", dirs["p2"]); st != "hit_ready" {
		t.Fatalf("expected hit_ready, got %s", st)
	}
	for _, sl := range srv.warmPool.Snapshot().Slots {
		if sl.ProjectID == "p2" && sl.LastUsedAt == beforeP2 {
			t.Fatalf("expected last_used_at refreshed on hit_ready")
		}
	}

	// Overflow 3 -> 4 (hard_cap=4) with zero evictions.
	advance(10 * time.Second)
	gate := make(chan struct{})
	startedP3 := make(chan struct{}, 1)
	fake.mu.Lock()
	fake.onNewFn = func(pool, cwd, sid string, _ []string, _ func(string, any)) *acp.RPCError {
		if cwd == dirs["p3"] {
			startedP3 <- struct{}{}
			<-gate
		}
		return nil
	}
	fake.mu.Unlock()
	if st := srv.warmPool.Hint(acp.PoolStandard, "p3", dirs["p3"]); st != "queued" {
		t.Fatalf("expected queued for overflow p3, got %s", st)
	}
	<-startedP3
	if st := srv.warmPool.Hint(acp.PoolStandard, "p3", dirs["p3"]); st != "hit_warming" {
		t.Fatalf("expected hit_warming for in-flight p3, got %s", st)
	}
	close(gate)
	waitWarmCond(t, 5*time.Second, "4 ready slots at hard cap", func() bool {
		s := srv.warmPool.Snapshot()
		return s.ReadyCount == 4 && s.Evictions == 0
	})

	// Verify eviction order: first recent (p2), then hint (p3) — even after refreshing p2 earlier.
	fake.mu.Lock()
	fake.onNewFn = nil
	fake.mu.Unlock()
	advance(10 * time.Second)
	if st := srv.warmPool.Hint(acp.PoolStandard, "p4", dirs["p4"]); st != "queued" {
		t.Fatalf("expected queued for p4, got %s", st)
	}
	waitWarmCond(t, 5*time.Second, "p4 ready after evicting recent p2", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 4
	})
	hasProj := func(pool, pid string) bool {
		for _, sl := range srv.warmPool.Snapshot().Slots {
			if sl.Pool == pool && sl.ProjectID == pid {
				return true
			}
		}
		return false
	}
	if hasProj(acp.PoolStandard, "p2") || !hasProj(acp.PoolStandard, "p4") {
		t.Fatalf("expected recent p2 evicted for p4, got %+v", srv.warmPool.Snapshot().Slots)
	}

	// Next eviction picks oldest hint/refill (p3 is older than p4) when requesting lazy sandbox slot.
	advance(10 * time.Second)
	if st := srv.warmPool.Hint(acp.PoolSandbox, "p1", dirs["p1"]); st != "queued" {
		t.Fatalf("expected queued for sandbox p1, got %s", st)
	}
	waitWarmCond(t, 5*time.Second, "sandbox p1 ready sharing hard cap 4", func() bool {
		s := srv.warmPool.Snapshot()
		return s.ReadyCount == 4 && s.Evictions == 2
	})
	if fake.getSpawnCount(acp.PoolSandbox) != 1 {
		t.Fatalf("expected sandbox spawned lazily once, got %d", fake.getSpawnCount(acp.PoolSandbox))
	}
	if hasProj(acp.PoolStandard, "p3") || !hasProj(acp.PoolSandbox, "p1") {
		t.Fatalf("expected oldest hint p3 evicted for sandbox p1, got %+v", srv.warmPool.Snapshot().Slots)
	}

	// Verify no_project evicted before most_active when no recent/hint/refill remain.
	srv.warmPool.mu.Lock()
	kept := srv.warmPool.slots[:0]
	var removedIDs []string
	for _, sl := range srv.warmPool.slots {
		if sl.role == warmRoleMostActive || sl.role == warmRoleNoProject {
			kept = append(kept, sl)
		} else {
			removedIDs = append(removedIDs, sl.sessionID)
		}
	}
	srv.warmPool.slots = kept
	srv.warmPool.hardCap = 2
	srv.warmPool.mu.Unlock()
	for _, id := range removedIDs {
		srv.warmPool.closeAndRetireAsync(id)
	}
	advance(10 * time.Second)
	if st := srv.warmPool.Hint(acp.PoolStandard, "p5", dirs["p5"]); st != "queued" {
		t.Fatalf("expected queued for p5, got %s", st)
	}
	waitWarmCond(t, 5*time.Second, "p5 ready after evicting no_project", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 2
	})
	if hasProj(acp.PoolStandard, warmNoProjectID) || !hasProj(acp.PoolStandard, "p1") {
		t.Fatalf("expected no_project evicted before most_active p1, got %+v", srv.warmPool.Snapshot().Slots)
	}

	// Evicted IDs are closed and persisted in retired_acp_sessions.
	waitWarmCond(t, 5*time.Second, "evicted sessions closed", func() bool {
		return len(fake.getClosedIDs()) >= 3
	})
	retired, err := srv.store.ListRetiredACPSessions(context.Background())
	if err != nil || len(retired) < 3 {
		t.Fatalf("expected >= 3 retired ACP sessions in SQLite, got %v (%v)", retired, err)
	}

	// When all unclaimed slots are warming, evict lowest-priority warming slot and discard its late result.
	fake2 := newWarmFakeACP()
	gate2 := make(chan struct{})
	var p1WarmID, p2WarmID atomic.Value
	bothStarted := make(chan struct{}, 2)
	fake2.onNewFn = func(_, cwd, sid string, _ []string, _ func(string, any)) *acp.RPCError {
		if strings.HasSuffix(cwd, "proj-p1") {
			p1WarmID.Store(sid)
			bothStarted <- struct{}{}
			<-gate2
		} else if strings.HasSuffix(cwd, "proj-p2") {
			p2WarmID.Store(sid)
			bothStarted <- struct{}{}
			<-gate2
		}
		return nil
	}
	_, srv2, _, dirs2 := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(0), MaxOverflow: intPtr(1)}, []string{"p1", "p2", "p3"}, fake2, nil, false)
	if st := srv2.warmPool.Hint(acp.PoolStandard, "p1", dirs2["p1"]); st != "queued" {
		t.Fatalf("got %s", st)
	}
	time.Sleep(5 * time.Millisecond)
	if st := srv2.warmPool.Hint(acp.PoolStandard, "p2", dirs2["p2"]); st != "queued" {
		t.Fatalf("got %s", st)
	}
	<-bothStarted
	<-bothStarted
	if st := srv2.warmPool.Hint(acp.PoolStandard, "p3", dirs2["p3"]); st != "queued" {
		t.Fatalf("got %s", st)
	}
	close(gate2)
	waitWarmCond(t, 5*time.Second, "evicted warming slot closed/retired", func() bool {
		return srv2.warmPool.Snapshot().Evictions == 1 && srv2.warmPool.Snapshot().ReadyCount == 2 && p1WarmID.Load() != nil
	})
	_ = p2WarmID.Load()
	evictedID := p1WarmID.Load().(string)
	waitWarmCond(t, 5*time.Second, "evicted warming ID closed and durably retired", func() bool {
		retired, err := srv2.store.ListRetiredACPSessions(context.Background())
		return err == nil && slices.Contains(retired, evictedID) && slices.Contains(fake2.getClosedIDs(), evictedID)
	})
	if err := srv2.syncSessionsFromACP(context.Background(), true); err != nil {
		t.Fatal(err)
	}
	if _, err := srv2.store.GetSession(context.Background(), evictedID); err == nil {
		t.Fatal("evicted ID imported from upstream history")
	}

}

func TestWarmPoolInflightClaimCoalesceAndCancel(t *testing.T) {
	fake := newWarmFakeACP()
	gate := make(chan struct{})
	started := make(chan struct{}, 2)
	fake.onNewFn = func(_, _, _ string, _ []string, _ func(string, any)) *acp.RPCError {
		started <- struct{}{}
		<-gate
		return nil
	}
	_, srv, _, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(0), MinIdle: intPtr(0), MaxOverflow: intPtr(1)}, []string{"p1", "p2"}, fake, nil, true)

	if st := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"]); st != "queued" {
		t.Fatalf("expected queued, got %s", st)
	}
	<-started

	// Cancelled caller returns the still-warming slot back to the pool when under hard_cap.
	cancelCtx, cancel := context.WithCancel(context.Background())
	go func() {
		time.Sleep(25 * time.Millisecond)
		cancel()
	}()
	if _, _, ok := srv.warmPool.Claim(cancelCtx, acp.PoolStandard, "p1", dirs["p1"]); ok {
		t.Fatalf("expected cancelled Claim to return false")
	}

	// Second caller coalesces onto the same warming slot without triggering a second session/new.
	type claimRes struct {
		meta *acp.SessionMeta
		ok   bool
	}
	resCh := make(chan claimRes, 1)
	go func() {
		meta, _, ok := srv.warmPool.Claim(context.Background(), acp.PoolStandard, "p1", dirs["p1"])
		resCh <- claimRes{meta: meta, ok: ok}
	}()
	waitWarmCond(t, 2*time.Second, "slot claimed while warming", func() bool {
		srv.warmPool.mu.Lock()
		defer srv.warmPool.mu.Unlock()
		return len(srv.warmPool.slots) == 1 && srv.warmPool.slots[0].claimed
	})
	close(gate)
	got := <-resCh
	if !got.ok || got.meta == nil {
		t.Fatalf("expected coalesced inflight claim hit, got %+v", got)
	}
	if srv.warmPool.Snapshot().InflightHits != 1 {
		t.Fatalf("expected inflight_hits=1, got %+v", srv.warmPool.Snapshot())
	}
	if len(fake.getNewReqs()) != 1 {
		t.Fatalf("expected single session/new RPC, got %d", len(fake.getNewReqs()))
	}

	// Caller cancellation when hard_cap is already full evicts/cancels the warming slot instead of exceeding hard_cap.
	gateFull := make(chan struct{})
	startedFull := make(chan struct{}, 1)
	fake.mu.Lock()
	fake.onNewFn = func(_, cwd, _ string, _ []string, _ func(string, any)) *acp.RPCError {
		if cwd == dirs["p1"] {
			startedFull <- struct{}{}
			<-gateFull
		}
		return nil
	}
	fake.mu.Unlock()
	if st := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"]); st != "queued" {
		t.Fatalf("expected queued, got %s", st)
	}
	<-startedFull
	c2, cancel2 := context.WithCancel(context.Background())
	doneClaim := make(chan bool, 1)
	go func() {
		_, _, ok := srv.warmPool.Claim(c2, acp.PoolStandard, "p1", dirs["p1"])
		doneClaim <- ok
	}()
	waitWarmCond(t, 2*time.Second, "p1 slot claimed leaving 0 unclaimed", func() bool {
		return srv.warmPool.Snapshot().WarmingCount == 0
	})
	// Fill hard_cap=1 with p2 while p1 is claimed.
	if st := srv.warmPool.Hint(acp.PoolStandard, "p2", dirs["p2"]); st != "queued" {
		t.Fatalf("expected queued p2, got %s", st)
	}
	waitWarmCond(t, 2*time.Second, "p2 queued behind the outstanding upstream resource", func() bool {
		return srv.warmPool.Snapshot().WarmingCount == 1
	})
	cancel2()
	if <-doneClaim {
		t.Fatalf("expected false after cancel")
	}
	close(gateFull)
	waitWarmCond(t, 2*time.Second, "hard_cap respected after cancel", func() bool {
		s := srv.warmPool.Snapshot()
		return s.ReadyCount == 1 && s.WarmingCount == 0
	})
}

func TestWarmPoolColdMissAdditionalDirsStaleGenAndCommitFailure(t *testing.T) {
	fake := newWarmFakeACP()
	extraDir := t.TempDir()
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(1), MaxOverflow: intPtr(1)}, []string{"p1", "p2"}, fake, nil, true)

	waitWarmCond(t, 5*time.Second, "1 startup slot ready for p1", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})

	// additional_dirs bypasses warm pool and forwards additionalDirectories.
	body, _ := json.Marshal(map[string]any{"project_id": "p1", "additional_dirs": []string{extraDir}})
	res := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(string(body)), "application/json")
	res.Body.Close()
	if res.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 for additional_dirs session, got %d", res.StatusCode)
	}
	reqs := fake.getNewReqs()
	last := reqs[len(reqs)-1]
	if !slices.Equal(last.AdditionalDirs, []string{extraDir}) {
		t.Fatalf("expected additionalDirectories [%s], got %v", extraDir, last.AdditionalDirs)
	}
	if srv.warmPool.Snapshot().Hits != 0 {
		t.Fatalf("expected additional_dirs create to bypass warm pool, hits=%d", srv.warmPool.Snapshot().Hits)
	}

	// Cold miss on p2 increments misses and keeps existing p1 warm slot.
	res2 := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"p2"}`), "application/json")
	res2.Body.Close()
	if res2.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 on cold miss, got %d", res2.StatusCode)
	}
	if srv.warmPool.Snapshot().Misses != 1 {
		t.Fatalf("expected misses=1, got %+v", srv.warmPool.Snapshot())
	}

	// Stale pool generation is discarded & retired on Claim.
	srv.warmPool.mu.Lock()
	staleID := srv.warmPool.slots[0].sessionID
	srv.warmPool.slots[0].poolGen = 999
	srv.warmPool.mu.Unlock()
	if _, _, ok := srv.warmPool.Claim(context.Background(), acp.PoolStandard, "p1", dirs["p1"]); ok {
		t.Fatalf("expected stale slot to be rejected")
	}
	waitWarmCond(t, 5*time.Second, "stale session closed", func() bool {
		return slices.Contains(fake.getClosedIDs(), staleID)
	})

	// DB commit failure closes and retires the newly created (or claimed) session.
	db, err := sql.Open("sqlite", filepath.Join(srv.cfg.Storage.DataDir, "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(`CREATE TRIGGER fail_session_insert BEFORE INSERT ON sessions BEGIN SELECT RAISE(FAIL, 'boom'); END;`); err != nil {
		t.Fatal(err)
	}
	beforeCount := len(fake.getNewReqs())
	res3 := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"p2"}`), "application/json")
	res3.Body.Close()
	if res3.StatusCode != http.StatusInternalServerError {
		t.Fatalf("expected 500 on simulated DB commit failure, got %d", res3.StatusCode)
	}
	reqsAfter := fake.getNewReqs()
	if len(reqsAfter) <= beforeCount {
		t.Fatalf("expected cold session/new before failed insert")
	}
	abortedID := reqsAfter[beforeCount].SessionID
	waitWarmCond(t, 5*time.Second, "aborted cold session closed", func() bool {
		return slices.Contains(fake.getClosedIDs(), abortedID)
	})
}

func TestWarmPoolProxyReloadReseeds(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"p1", "p2"}, fake, nil, true)
	waitWarmCond(t, 5*time.Second, "gen 1 seeded with 3 slots", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 3
	})
	gen1 := srv.acpMgr.PoolGeneration(acp.PoolStandard)
	srv.warmPool.mu.Lock()
	gen1IDs := make([]string, 0, len(srv.warmPool.slots))
	for _, sl := range srv.warmPool.slots {
		gen1IDs = append(gen1IDs, sl.sessionID)
	}
	srv.warmPool.mu.Unlock()

	reloaded, pending := srv.applyProxyReload(false)
	if !reloaded || pending {
		t.Fatalf("expected immediate proxy reload, got reloaded=%v pending=%v", reloaded, pending)
	}
	waitWarmCond(t, 5*time.Second, "gen 2 re-seeded with 3 slots", func() bool {
		return srv.acpMgr.PoolGeneration(acp.PoolStandard) > gen1 && srv.warmPool.Snapshot().ReadyCount == 3
	})
	closed := fake.getClosedIDs()
	for _, id := range gen1IDs {
		if !slices.Contains(closed, id) {
			t.Fatalf("expected gen-1 warm session %s closed on proxy reload; closed=%v", id, closed)
		}
	}
}

func TestWarmPoolUnexpectedExitBackoffAndAuthPause(t *testing.T) {
	fake := newWarmFakeACP()
	var failInitUntil atomic.Int32
	fake.initErrFn = func(pool string, spawnNum int) *acp.RPCError {
		if pool == acp.PoolStandard && int32(spawnNum) <= failInitUntil.Load() {
			return &acp.RPCError{Code: -32603, Message: "transient startup failure"}
		}
		return nil
	}
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(2), MinIdle: intPtr(1), MaxOverflow: intPtr(1)}, []string{"p1"}, fake, nil, false)
	srv.warmPool.backoffSchedule = []time.Duration{15 * time.Millisecond, 20 * time.Millisecond}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatal(err)
	}
	waitWarmCond(t, 5*time.Second, "initial 2 ready slots", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 2
	})

	// Crash standard; next 2 restart attempts fail transiently, 4th succeeds and re-seeds.
	failInitUntil.Store(3)
	fake.crashPool(acp.PoolStandard)
	waitWarmCond(t, 5*time.Second, "backoff recovery re-seeded standard", func() bool {
		return fake.getSpawnCount(acp.PoolStandard) >= 4 && srv.warmPool.Snapshot().ReadyCount == 2
	})

	// Sandbox crash does NOT respawn sandbox; refills 1 standard slot when unclaimed drops below min_idle.
	srv.warmPool.mu.Lock()
	drainCancels, drainReadyIDs := srv.warmPool.drainAllSlotsLocked()
	srv.warmPool.mu.Unlock()
	for _, cancelFn := range drainCancels {
		cancelFn()
	}
	srv.warmPool.closeAndRetireBatch(ctx, drainReadyIDs)
	if st := srv.warmPool.Hint(acp.PoolSandbox, "p1", dirs["p1"]); st != "queued" {
		t.Fatalf("expected sandbox queued, got %s", st)
	}
	waitWarmCond(t, 5*time.Second, "sandbox ready", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})
	fake.crashPool(acp.PoolSandbox)
	waitWarmCond(t, 5*time.Second, "standard refilled after sandbox exit without respawning sandbox", func() bool {
		s := srv.warmPool.Snapshot()
		return s.ReadyCount == 1 && len(s.Slots) == 1 && s.Slots[0].Pool == acp.PoolStandard
	})
	if fake.getSpawnCount(acp.PoolSandbox) != 1 {
		t.Fatalf("expected sandbox NOT respawned on crash, got %d", fake.getSpawnCount(acp.PoolSandbox))
	}

	// Unauthenticated pause drains slots and causes Hint to return skipped.
	srv.onACPServerStatus(true, acp.AuthStatusUnauthenticated)
	snap := srv.warmPool.Snapshot()
	if snap.PausedReason != acp.AuthStatusUnauthenticated || snap.ReadyCount != 0 || snap.WarmingCount != 0 {
		t.Fatalf("expected paused empty pool, got %+v", snap)
	}
	if st := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"]); st != "skipped" {
		t.Fatalf("expected skipped while paused, got %s", st)
	}

	// Successful user-driven POST /api/v1/sessions resumes and re-seeds.
	res := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"p1"}`), "application/json")
	res.Body.Close()
	if res.StatusCode != http.StatusCreated {
		t.Fatalf("expected 201 resuming auth, got %d", res.StatusCode)
	}
	waitWarmCond(t, 5*time.Second, "resumed and re-seeded", func() bool {
		s := srv.warmPool.Snapshot()
		return s.PausedReason == "" && s.ReadyCount == 2
	})
}

func TestWarmPoolEventSuppressionAndSyncOverlap(t *testing.T) {
	fake := newWarmFakeACP()
	fake.emitCmdsBeforeID = true
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(0), MaxOverflow: intPtr(1)}, []string{"p1"}, fake, nil, false)

	// Connect WS subscriber before starting ACP so any leaked broadcast would be observed.
	wsURL := "ws" + strings.TrimPrefix(ts.URL, "http") + "/api/v1/ws"
	wsCtx, wsCancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer wsCancel()
	conn, _, err := websocket.Dial(wsCtx, wsURL, &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": []string{"Bearer " + token}},
	})
	if err != nil {
		t.Fatalf("ws dial: %v", err)
	}
	defer conn.CloseNow()
	// Discard initial sync.snapshot frame.
	if _, _, err := conn.Read(wsCtx); err != nil {
		t.Fatalf("ws snapshot read: %v", err)
	}
	wsUpdates := make(chan store.Event, 16)
	go func() {
		for {
			_, data, err := conn.Read(wsCtx)
			if err != nil {
				return
			}
			var ev store.Event
			if json.Unmarshal(data, &ev) == nil {
				wsUpdates <- ev
			}
		}
	}()

	if err := srv.StartACP(wsCtx); err != nil {
		t.Fatal(err)
	}
	waitWarmCond(t, 5*time.Second, "warm slot seeded with available_commands_update", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})
	srv.warmPool.mu.Lock()
	warmID := srv.warmPool.slots[0].sessionID
	srv.warmPool.mu.Unlock()

	// Also emit an extra update while warm slot is sitting idle.
	srv.onACPUpdate(acp.PoolStandard, &acp.NormalizedUpdate{
		SessionID: warmID,
		Kind:      "available_commands",
		EmitEvent: true,
		Payload:   map[string]any{"kind": "available_commands", "commands": []any{}},
	})

	events, err := srv.store.ListSessionEvents(context.Background(), warmID, 0, 50)
	if err != nil || len(events) != 0 {
		t.Fatalf("expected 0 persisted events for unassigned warm session, got %+v (%v)", events, err)
	}
	time.Sleep(40 * time.Millisecond)
	for len(wsUpdates) > 0 {
		ev := <-wsUpdates
		if ev.SessionID == warmID && ev.Type == "session.update" {
			t.Fatalf("leaked WS session.update for unassigned warm session: %+v", ev)
		}
	}

	// Claiming via POST /api/v1/sessions returns cached slash commands.
	res := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"p1"}`), "application/json")
	defer res.Body.Close()
	var created struct {
		SessionID         string                 `json:"session_id"`
		AvailableCommands []acp.AvailableCommand `json:"available_commands"`
	}
	if err := json.NewDecoder(res.Body).Decode(&created); err != nil {
		t.Fatal(err)
	}
	if created.SessionID != warmID || len(created.AvailableCommands) != 2 {
		t.Fatalf("expected claimed warmID=%s with 2 cached commands, got id=%s cmds=%+v", warmID, created.SessionID, created.AvailableCommands)
	}

	// Overlap isolation: block a warm session/new while session/list exposes an unknown ID + the warm slot ID.
	gate := make(chan struct{})
	inFlight := make(chan struct{}, 1)
	fake.mu.Lock()
	fake.listItems = []acp.SessionListItem{
		{SessionID: "unknown-external", Cwd: dirs["p1"], Title: "External", UpdatedAt: time.Now().UTC()},
	}
	fake.onNewFn = func(_, _, _ string, _ []string, _ func(string, any)) *acp.RPCError {
		inFlight <- struct{}{}
		<-gate
		return nil
	}
	fake.mu.Unlock()

	if st := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"]); st != "queued" {
		t.Fatalf("expected queued, got %s", st)
	}
	<-inFlight

	syncCtx, syncCancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer syncCancel()
	if err := srv.syncSessionsFromACP(syncCtx, true); err != nil {
		t.Fatalf("syncSessionsFromACP blocked or failed during in-flight create: %v", err)
	}
	if _, err := srv.store.GetSession(context.Background(), "unknown-external"); err == nil {
		t.Fatalf("expected unknown session skipped when overlapping in-flight session/new")
	}

	close(gate)
	waitWarmCond(t, 5*time.Second, "deferred sync imports genuine external session without importing warm slot", func() bool {
		_, err := srv.store.GetSession(context.Background(), "unknown-external")
		return err == nil && srv.warmPool.Snapshot().ReadyCount == 1
	})
	srv.warmPool.mu.Lock()
	secondWarmID := srv.warmPool.slots[0].sessionID
	srv.warmPool.mu.Unlock()
	fake.mu.Lock()
	fake.listItems = append(fake.listItems, acp.SessionListItem{SessionID: secondWarmID, Cwd: dirs["p1"], UpdatedAt: time.Now().UTC()})
	fake.mu.Unlock()
	if err := srv.syncSessionsFromACP(context.Background(), true); err != nil {
		t.Fatal(err)
	}
	if _, err := srv.store.GetSession(context.Background(), secondWarmID); err == nil {
		t.Fatalf("expected warmACPIDs session %s excluded from session/list sync", secondWarmID)
	}
}

func TestWarmPoolShutdownClosesAndRetires(t *testing.T) {
	fake := newWarmFakeACP()
	gate := make(chan struct{})
	defer close(gate)
	warmingStarted := make(chan struct{}, 1)
	_, srv, _, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(0), MaxOverflow: intPtr(1)}, []string{"p1", "p2"}, fake, nil, true)
	waitWarmCond(t, 5*time.Second, "p1 ready", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})
	srv.warmPool.mu.Lock()
	readyID := srv.warmPool.slots[0].sessionID
	srv.warmPool.mu.Unlock()

	fake.mu.Lock()
	fake.onNewFn = func(_, cwd, _ string, _ []string, _ func(string, any)) *acp.RPCError {
		if cwd == dirs["p2"] {
			warmingStarted <- struct{}{}
			<-gate
		}
		return nil
	}
	fake.mu.Unlock()
	if st := srv.warmPool.Hint(acp.PoolStandard, "p2", dirs["p2"]); st != "queued" {
		t.Fatalf("expected queued, got %s", st)
	}
	<-warmingStarted

	start := time.Now()
	srv.Shutdown()
	if elapsed := time.Since(start); elapsed >= 3*time.Second {
		t.Fatalf("Shutdown took too long: %v", elapsed)
	}
	if !slices.Contains(fake.getClosedIDs(), readyID) {
		t.Fatalf("expected ready warm session %s closed on shutdown; closed=%v", readyID, fake.getClosedIDs())
	}
	retired, err := srv.store.ListRetiredACPSessions(context.Background())
	if err != nil || !slices.Contains(retired, readyID) {
		t.Fatalf("expected ready warm session %s retired on shutdown; retired=%v (%v)", readyID, retired, err)
	}
}

func TestPrewarmEndpointAndInfoWarmPoolPayload(t *testing.T) {
	fake := newWarmFakeACP()
	gate := make(chan struct{})
	defer close(gate)
	fake.onNewFn = func(_, cwd, _ string, _ []string, _ func(string, any)) *acp.RPCError {
		if strings.HasSuffix(cwd, "proj-slow") {
			<-gate
		}
		return nil
	}
	ts, srv, token, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"p1", "p2", "slow", "missing"}, fake, nil, true)
	_ = os.RemoveAll(dirs["missing"])
	home, _ := os.UserHomeDir()
	if home != "" {
		srv.cfgMu.Lock()
		srv.cfg.Projects = append(srv.cfg.Projects, config.ProjectConfig{ID: "gem", Name: "gem", Path: filepath.Join(home, ".gemini")})
		srv.cfgMu.Unlock()
	}

	waitWarmCond(t, 5*time.Second, "startup 3 ready slots", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 3
	})

	// Unauthenticated rejected.
	rUnauth, err := http.Post(ts.URL+"/api/v1/sessions/prewarm", "application/json", strings.NewReader(`{}`))
	if err != nil {
		t.Fatal(err)
	}
	rUnauth.Body.Close()
	if rUnauth.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", rUnauth.StatusCode)
	}

	// Bad JSON -> 400.
	rBad := doReq(t, "POST", ts.URL+"/api/v1/sessions/prewarm", token, strings.NewReader(`{bad`), "application/json")
	rBad.Body.Close()
	if rBad.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400, got %d", rBad.StatusCode)
	}

	// Unknown project -> 404.
	rUnknown := doReq(t, "POST", ts.URL+"/api/v1/sessions/prewarm", token, strings.NewReader(`{"project_id":"nope"}`), "application/json")
	rUnknown.Body.Close()
	if rUnknown.StatusCode != http.StatusNotFound {
		t.Fatalf("expected 404, got %d", rUnknown.StatusCode)
	}

	// Missing dir -> 400.
	rMissing := doReq(t, "POST", ts.URL+"/api/v1/sessions/prewarm", token, strings.NewReader(`{"project_id":"missing"}`), "application/json")
	rMissing.Body.Close()
	if rMissing.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for missing dir, got %d", rMissing.StatusCode)
	}

	// Blocked ~/.gemini path -> 403.
	if home != "" {
		rGem := doReq(t, "POST", ts.URL+"/api/v1/sessions/prewarm", token, strings.NewReader(`{"project_id":"gem"}`), "application/json")
		rGem.Body.Close()
		if rGem.StatusCode != http.StatusForbidden {
			t.Fatalf("expected 403 for .gemini path, got %d", rGem.StatusCode)
		}
	}

	// Projectless "__none__" hits the seeded no_project ready slot.
	rNone := doReq(t, "POST", ts.URL+"/api/v1/sessions/prewarm", token, strings.NewReader(`{"project_id":"__none__","sandbox":false}`), "application/json")
	defer rNone.Body.Close()
	var noneResp struct {
		Status    string `json:"status"`
		Pool      string `json:"pool"`
		ProjectID string `json:"project_id"`
	}
	if err := json.NewDecoder(rNone.Body).Decode(&noneResp); err != nil {
		t.Fatal(err)
	}
	if rNone.StatusCode != http.StatusAccepted || noneResp.Status != "hit_ready" || noneResp.Pool != acp.PoolStandard || noneResp.ProjectID != "" {
		t.Fatalf("unexpected __none__ prewarm response: status=%d body=%+v", rNone.StatusCode, noneResp)
	}

	// Valid async hint returns 202 immediately without blocking on slow session/new.
	start := time.Now()
	rSlow := doReq(t, "POST", ts.URL+"/api/v1/sessions/prewarm", token, strings.NewReader(`{"project_id":"slow","sandbox":true}`), "application/json")
	defer rSlow.Body.Close()
	if rSlow.StatusCode != http.StatusAccepted || time.Since(start) > time.Second {
		t.Fatalf("expected immediate 202, got status=%d elapsed=%v", rSlow.StatusCode, time.Since(start))
	}
	var preResp struct {
		Status    string `json:"status"`
		Pool      string `json:"pool"`
		ProjectID string `json:"project_id"`
	}
	if err := json.NewDecoder(rSlow.Body).Decode(&preResp); err != nil {
		t.Fatal(err)
	}
	if preResp.Status != "queued" || preResp.Pool != acp.PoolSandbox || preResp.ProjectID != "slow" {
		t.Fatalf("unexpected prewarm response: %+v", preResp)
	}

	// GET /api/v1/info contains warm_pool telemetry with NO raw session IDs or filesystem paths.
	rInfo := doReq(t, "GET", ts.URL+"/api/v1/info", token, nil, "")
	defer rInfo.Body.Close()
	rawBytes, err := io.ReadAll(rInfo.Body)
	if err != nil {
		t.Fatal(err)
	}
	rawStr := string(rawBytes)
	if strings.Contains(rawStr, "warm-fake-") {
		t.Fatalf("GET /api/v1/info leaked raw ACP session ID: %s", rawStr)
	}
	if strings.Contains(rawStr, dirs["p1"]) || strings.Contains(rawStr, dirs[warmNoProjectID]) {
		t.Fatalf("GET /api/v1/info leaked filesystem path: %s", rawStr)
	}
	var info struct {
		WarmPool *WarmPoolStatus `json:"warm_pool"`
	}
	if err := json.Unmarshal(rawBytes, &info); err != nil || info.WarmPool == nil {
		t.Fatalf("expected warm_pool in /api/v1/info, err=%v raw=%s", err, rawStr)
	}
	wp := info.WarmPool
	if !wp.Enabled || wp.InitialIdle != 3 || wp.MinIdle != 1 || wp.MaxOverflow != 1 || wp.HardCap != 4 {
		t.Fatalf("unexpected warm_pool config fields: %+v", wp)
	}
	if wp.ReadyCount != 3 || wp.WarmingCount != 1 || len(wp.Slots) != 4 {
		t.Fatalf("expected ready=3 warming=1 len(slots)=4, got %+v", wp)
	}
	sawNone := false
	for _, sl := range wp.Slots {
		if sl.ProjectID == warmNoProjectID && sl.Role == warmRoleNoProject {
			sawNone = true
		}
	}
	if !sawNone {
		t.Fatalf("expected __none__ slot in /api/v1/info warm_pool.slots: %+v", wp.Slots)
	}

	// Disabled warm pool returns {"status":"disabled"}.
	fakeDis := newWarmFakeACP()
	tsDis, _, tokDis, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{Enabled: boolPtr(false)}, []string{"p1"}, fakeDis, nil, true)
	rDis := doReq(t, "POST", tsDis.URL+"/api/v1/sessions/prewarm", tokDis, strings.NewReader(`{"project_id":"p1"}`), "application/json")
	defer rDis.Body.Close()
	var disResp map[string]string
	_ = json.NewDecoder(rDis.Body).Decode(&disResp)
	if rDis.StatusCode != http.StatusAccepted || disResp["status"] != "disabled" {
		t.Fatalf("expected 202 disabled, got %d %+v", rDis.StatusCode, disResp)
	}
}

func TestWarmPoolClaimRejectsReadySlotDrainedDuringLiveCheck(t *testing.T) {
	cases := []struct {
		name        string
		expectClose bool
		drain       func(srv *Server, gen uint64)
	}{
		{
			name:        "pause",
			expectClose: true,
			drain:       func(srv *Server, _ uint64) { srv.warmPool.Pause(acp.AuthStatusUnauthenticated) },
		},
		{
			name:        "begin_reload",
			expectClose: true,
			drain:       func(srv *Server, _ uint64) { srv.warmPool.BeginReload(context.Background()) },
		},
		{
			name:        "shutdown",
			expectClose: true,
			drain:       func(srv *Server, _ uint64) { srv.warmPool.Shutdown(context.Background()) },
		},
		{
			name:        "invalidate_pool",
			expectClose: false,
			drain:       func(srv *Server, gen uint64) { srv.warmPool.InvalidatePool(acp.PoolStandard, gen) },
		},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			fake := newWarmFakeACP()
			_, srv, _, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(0), MaxOverflow: intPtr(1)}, []string{"p1"}, fake, nil, true)
			waitWarmCond(t, 5*time.Second, "1 ready slot", func() bool {
				return srv.warmPool.Snapshot().ReadyCount == 1
			})
			srv.warmPool.mu.Lock()
			sid := srv.warmPool.slots[0].sessionID
			gen := srv.warmPool.slots[0].poolGen
			srv.warmPool.mu.Unlock()

			var once sync.Once
			srv.warmPool.isSessionLiveFn = func(id, _ string, _ uint64) bool {
				if id == sid {
					once.Do(func() { tc.drain(srv, gen) })
				}
				return true
			}

			meta, _, ok := srv.warmPool.Claim(context.Background(), acp.PoolStandard, "p1", dirs["p1"])
			if ok || meta != nil {
				t.Fatalf("expected Claim to reject concurrently drained slot %s, got ok=%v meta=%+v", sid, ok, meta)
			}
			snap := srv.warmPool.Snapshot()
			if snap.Hits != 0 || snap.Misses != 1 {
				t.Fatalf("expected hits=0 misses=1, got %+v", snap)
			}
			waitWarmCond(t, 5*time.Second, "drained slot retired", func() bool {
				retired, err := srv.store.ListRetiredACPSessions(context.Background())
				return err == nil && slices.Contains(retired, sid)
			})
			if tc.expectClose {
				waitWarmCond(t, 5*time.Second, "drained slot closed once", func() bool {
					return slices.Contains(fake.getClosedIDs(), sid)
				})
				time.Sleep(30 * time.Millisecond)
				closeCount := 0
				for _, cid := range fake.getClosedIDs() {
					if cid == sid {
						closeCount++
					}
				}
				if closeCount != 1 {
					t.Fatalf("expected exactly 1 CloseSession call for %s, got %d", sid, closeCount)
				}
			}
		})
	}
}

func TestWarmPoolHintAfterStaleDiscardRespectsLifecycleGuards(t *testing.T) {
	cases := []struct {
		name       string
		transition func(srv *Server)
	}{
		{"shutdown", func(srv *Server) { srv.warmPool.Shutdown(context.Background()) }},
		{"begin_reload", func(srv *Server) { srv.warmPool.BeginReload(context.Background()) }},
		{"pause", func(srv *Server) { srv.warmPool.Pause(acp.AuthStatusUnauthenticated) }},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			fake := newWarmFakeACP()
			_, srv, _, dirs := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(0), MaxOverflow: intPtr(1)}, []string{"p1"}, fake, nil, true)
			waitWarmCond(t, 5*time.Second, "1 ready slot", func() bool {
				return srv.warmPool.Snapshot().ReadyCount == 1
			})
			beforeNews := len(fake.getNewReqs())

			srv.warmPool.isSessionLiveFn = func(_, _ string, _ uint64) bool { return false }
			var once sync.Once
			srv.warmPool.onDiscardStaleFn = func(_ string) {
				once.Do(func() { tc.transition(srv) })
			}

			got := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"])
			if got != "skipped" {
				t.Fatalf("expected skipped after %s during stale discard, got %q", tc.name, got)
			}
			time.Sleep(30 * time.Millisecond)
			if afterNews := len(fake.getNewReqs()); afterNews != beforeNews {
				t.Fatalf("expected no session/new spawned after %s, before=%d after=%d", tc.name, beforeNews, afterNews)
			}
			snap := srv.warmPool.Snapshot()
			if snap.ReadyCount != 0 || snap.WarmingCount != 0 {
				t.Fatalf("expected empty pool after %s, got %+v", tc.name, snap)
			}
		})
	}
}

func TestWarmPoolRecoveryGenSurvivesStopBeforeOldDefer(t *testing.T) {
	fake := newWarmFakeACP()
	oldInInit := make(chan struct{}, 1)
	releaseOldInit := make(chan struct{})
	fake.initErrFn = func(pool string, spawnNum int) *acp.RPCError {
		if pool == acp.PoolStandard && spawnNum == 2 {
			select {
			case oldInInit <- struct{}{}:
			default:
			}
			<-releaseOldInit
			return &acp.RPCError{Code: -32603, Message: "old attempt failed"}
		}
		return nil
	}

	_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(1), MaxOverflow: intPtr(1)}, []string{"p1"}, fake, nil, false)
	srv.warmPool.backoffSchedule = []time.Duration{10 * time.Millisecond, 15 * time.Millisecond}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	if err := srv.StartACP(ctx); err != nil {
		t.Fatal(err)
	}
	waitWarmCond(t, 5*time.Second, "initial ready slot", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})

	// Crash standard so recovery loop #1 blocks inside initialize (spawnNum == 2).
	fake.crashPool(acp.PoolStandard)
	select {
	case <-oldInInit:
	case <-time.After(5 * time.Second):
		t.Fatal("timed out waiting for first recovery attempt")
	}

	// Trigger reload stop+restart BEFORE recovery loop #1 exits and runs its defer.
	epoch := srv.warmPool.BeginReload(context.Background())
	srv.warmPool.FinishReload(epoch, fmt.Errorf("transient reload start failure"))

	srv.warmPool.mu.Lock()
	recActive := srv.warmPool.recovering
	newGen := srv.warmPool.recoveryGen
	srv.warmPool.mu.Unlock()
	if !recActive || newGen == 0 {
		close(releaseOldInit)
		t.Fatalf("expected replacement recovery loop started across stopRecoveryLocked, recovering=%v recoveryGen=%d", recActive, newGen)
	}

	// Releasing the stale attempt lets its defer run; recoveryGen prevents clearing the new loop's state.
	close(releaseOldInit)
	waitWarmCond(t, 5*time.Second, "replacement recovery loop spawns standard and reseeds", func() bool {
		return fake.getSpawnCount(acp.PoolStandard) >= 3 && srv.warmPool.Snapshot().ReadyCount == 1
	})
}

func TestWarmPoolIgnoresExtraAppDataDirExit(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{InitialIdle: intPtr(2), MinIdle: intPtr(1), MaxOverflow: intPtr(1)}, []string{"p1"}, fake, nil, true)
	waitWarmCond(t, 5*time.Second, "2 standard ready slots", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 2
	})
	gen := srv.acpMgr.PoolGeneration(acp.PoolStandard)
	srv.warmPool.mu.Lock()
	origIDs := []string{srv.warmPool.slots[0].sessionID, srv.warmPool.slots[1].sessionID}
	srv.warmPool.mu.Unlock()

	srv.warmPool.InvalidatePool("appdir:antigravity-cli", gen)
	srv.warmPool.HandleUnexpectedExit("appdir:antigravity-cli", gen)

	srv.warmPool.mu.Lock()
	gotIDs := make([]string, len(srv.warmPool.slots))
	for i, sl := range srv.warmPool.slots {
		gotIDs[i] = sl.sessionID
	}
	recovering := srv.warmPool.recovering
	srv.warmPool.mu.Unlock()
	if !slices.Equal(gotIDs, origIDs) || recovering {
		t.Fatalf("appdir exit affected standard pool: gotIDs=%v origIDs=%v recovering=%v", gotIDs, origIDs, recovering)
	}
	if len(fake.getClosedIDs()) != 0 || fake.getSpawnCount(acp.PoolStandard) != 1 {
		t.Fatalf("expected no closes or respawns, closed=%v spawns=%d", fake.getClosedIDs(), fake.getSpawnCount(acp.PoolStandard))
	}
}

func TestWarmPoolRejectsDefaultCwdGeminiSymlinkAndBlankEnsureMinIdle(t *testing.T) {
	fakeHome := t.TempDir()
	t.Setenv("HOME", fakeHome)
	fakeGemini := filepath.Join(fakeHome, ".gemini")
	if err := os.MkdirAll(fakeGemini, 0700); err != nil {
		t.Fatal(err)
	}
	linkDir := filepath.Join(t.TempDir(), "ws-link")
	if err := os.Symlink(fakeGemini, linkDir); err != nil {
		t.Fatalf("symlink: %v", err)
	}
	nestedUnderLink := filepath.Join(linkDir, "nested")
	danglingLink := filepath.Join(t.TempDir(), "dangling-link")
	if err := os.Symlink(filepath.Join(fakeGemini, "missing-leaf"), danglingLink); err != nil {
		t.Fatalf("dangling symlink: %v", err)
	}

	for _, candidate := range []string{linkDir, nestedUnderLink, danglingLink} {
		if _, ok := isSafeDefaultWorkspacePath(candidate); ok {
			t.Fatalf("expected isSafeDefaultWorkspacePath to reject %q", candidate)
		}
	}

	fake := newWarmFakeACP()
	_, srv, _, _ := setupWarmPoolTestEnv(t, config.WarmPoolConfig{}, []string{"p1"}, fake, nil, false)
	srv.cfgMu.Lock()
	srv.cfg.Agy.DefaultCwd = linkDir
	srv.cfgMu.Unlock()
	got := targetPairs(srv.warmPool.planStartupTargets())
	want := []string{"p1:most_active", "p1:recent"}
	if !slices.Equal(got, want) {
		t.Fatalf("expected __none__ omitted for symlinked defaultCwd, got %v want %v", got, want)
	}

	// With zero configured projects and blocked defaultCwd, no startup targets are emitted.
	srv.cfgMu.Lock()
	srv.cfg.Projects = nil
	srv.cfgMu.Unlock()
	if gotEmpty := srv.warmPool.planStartupTargets(); len(gotEmpty) != 0 {
		t.Fatalf("expected empty startup targets, got %v", gotEmpty)
	}

	// Ensure runWarmSlot refuses a warmNoProjectID slot pointing at nestedUnderLink without invoking session/new.
	srv.warmPool.mu.Lock()
	srv.warmPool.nextSlotID++
	sl := &warmSlot{
		id:        srv.warmPool.nextSlotID,
		pool:      acp.PoolStandard,
		projectID: warmNoProjectID,
		cwd:       nestedUnderLink,
		cwdKey:    normalizeCwdKey(nestedUnderLink),
		role:      warmRoleNoProject,
		state:     warmStateWarming,
	}
	srv.warmPool.spawnSlotLocked(sl)
	done := sl.done
	srv.warmPool.mu.Unlock()
	<-done
	if sl.err == nil {
		t.Fatalf("expected runWarmSlot to fail for symlinked defaultCwd")
	}
	if _, statErr := os.Lstat(nestedUnderLink); !os.IsNotExist(statErr) {
		t.Fatalf("expected nested dir under symlinked .gemini not created, statErr=%v", statErr)
	}

	// Whitespace-only cwd to EnsureMinIdle must be ignored rather than cleaned to ".".
	srv.warmPool.EnsureMinIdle(acp.PoolStandard, "p1", "   ")
	if len(fake.getNewReqs()) != 0 {
		t.Fatalf("expected 0 session/new calls, got %+v", fake.getNewReqs())
	}
}
