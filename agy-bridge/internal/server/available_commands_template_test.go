package server

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"log/slog"
	"net/http"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

func fixtureCommands(names ...string) []acp.AvailableCommand {
	out := make([]acp.AvailableCommand, 0, len(names))
	for _, name := range names {
		out = append(out, acp.AvailableCommand{
			Name:        name,
			Description: name + " description",
		})
	}
	return out
}

func decodeOptionalAvailableCommands(t *testing.T, body []byte) ([]acp.AvailableCommand, bool) {
	t.Helper()
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(body, &fields); err != nil {
		t.Fatalf("unmarshal response: %v (%s)", err, body)
	}
	raw, ok := fields["available_commands"]
	if !ok {
		return nil, false
	}
	var cmds []acp.AvailableCommand
	if err := json.Unmarshal(raw, &cmds); err != nil {
		t.Fatalf("unmarshal available_commands: %v (%s)", err, raw)
	}
	return cmds, true
}

func infoAvailableCommands(t *testing.T, srv *Server, token string) ([]acp.AvailableCommand, bool) {
	t.Helper()
	body := configTemplateHTTP(t, srv, token, http.MethodGet, "/api/v1/info", "", http.StatusOK)
	return decodeOptionalAvailableCommands(t, body)
}

func requireAvailableCommands(t *testing.T, got, want []acp.AvailableCommand) {
	t.Helper()
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("available_commands = %#v, want %#v", got, want)
	}
}

func emitFakeCommands(sendNotify func(string, any), sid string, cmds []acp.AvailableCommand) {
	items := make([]map[string]any, 0, len(cmds))
	for _, c := range cmds {
		items = append(items, map[string]any{
			"name":        c.Name,
			"description": c.Description,
		})
	}
	sendNotify("session/update", map[string]any{
		"sessionId": sid,
		"update": map[string]any{
			"sessionUpdate":     "available_commands_update",
			"availableCommands": items,
		},
	})
}

func TestInfoAvailableCommandsPriority(t *testing.T) {
	warmMetaCmds := fixtureCommands("warm-meta")
	warmLiveCmds := fixtureCommands("warm-live")
	laterWarmCmds := fixtureCommands("warm-later")
	liveAlphaCmds := fixtureCommands("live-alpha")
	liveZetaCmds := fixtureCommands("live-zeta")
	savedCmds := fixtureCommands("saved")

	readyMeta := func(sid string, cmds []acp.AvailableCommand) *warmSlot {
		return &warmSlot{
			state:     warmStateReady,
			sessionID: sid,
			meta:      &acp.SessionMeta{SessionID: sid, AvailableCommands: cmds},
		}
	}

	tests := []struct {
		name      string
		slots     []*warmSlot
		warmLive  bool
		live      bool
		emptyLive bool
		persisted []acp.AvailableCommand
		want      []acp.AvailableCommand
		disabled  bool
		nilPool   bool
	}{
		{
			name:      "warm live overrides stale slot meta, other live, and persisted",
			slots:     []*warmSlot{readyMeta("z-warm", warmMetaCmds)},
			warmLive:  true,
			live:      true,
			persisted: savedCmds,
			want:      warmLiveCmds,
		},
		{
			name:      "warm slot meta fallback before live and persisted",
			slots:     []*warmSlot{readyMeta("z-warm", warmMetaCmds)},
			live:      true,
			persisted: savedCmds,
			want:      warmMetaCmds,
		},
		{
			name:  "first ready slot with commands wins",
			slots: []*warmSlot{{state: warmStateReady}, readyMeta("empty", nil), readyMeta("first", warmMetaCmds), readyMeta("second", laterWarmCmds)},
			want:  warmMetaCmds,
		},
		{
			name:      "sorted live before persisted",
			live:      true,
			emptyLive: true,
			persisted: savedCmds,
			want:      liveAlphaCmds,
		},
		{
			name:      "persisted fallback",
			persisted: savedCmds,
			want:      savedCmds,
		},
		{
			name:      "claimed skipped",
			slots:     []*warmSlot{{state: warmStateReady, sessionID: "z-warm", meta: &acp.SessionMeta{SessionID: "z-warm", AvailableCommands: warmMetaCmds}, claimed: true}},
			live:      true,
			persisted: savedCmds,
			want:      liveAlphaCmds,
		},
		{
			name:      "evicted skipped",
			slots:     []*warmSlot{{state: warmStateReady, sessionID: "z-warm", meta: &acp.SessionMeta{SessionID: "z-warm", AvailableCommands: warmMetaCmds}, evicted: true}},
			persisted: savedCmds,
			want:      savedCmds,
		},
		{
			name:      "warming skipped",
			slots:     []*warmSlot{{state: warmStateWarming, sessionID: "z-warm", meta: &acp.SessionMeta{SessionID: "z-warm", AvailableCommands: warmMetaCmds}}},
			persisted: savedCmds,
			want:      savedCmds,
		},
		{
			name: "none omitted",
		},
		{
			name:      "empty sources omitted",
			slots:     []*warmSlot{readyMeta("empty", []acp.AvailableCommand{})},
			emptyLive: true,
			persisted: []acp.AvailableCommand{{Name: "  "}, {Name: "/"}},
		},
		{
			name:     "disabled pool never starts",
			disabled: true,
		},
		{
			name:      "nil pool uses persisted fallback",
			nilPool:   true,
			persisted: savedCmds,
			want:      savedCmds,
		},
	}

	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			srv, token, fake := newConfigTemplateTestServer(t)
			ctx := context.Background()

			var (
				notifyMu   sync.Mutex
				sendNotify func(string, any)
			)
			fake.onNewFn = func(_, _, _ string, _ []string, fn func(string, any)) *acp.RPCError {
				notifyMu.Lock()
				sendNotify = fn
				notifyMu.Unlock()
				return nil
			}
			ensureNotify := func() func(string, any) {
				notifyMu.Lock()
				fn := sendNotify
				notifyMu.Unlock()
				if fn != nil {
					return fn
				}
				if _, _, err := srv.acpMgr.NewSessionInPoolWithGen(ctx, acp.PoolStandard, srv.cfg.DefaultWorkspaceDir(), nil); err != nil {
					t.Fatal(err)
				}
				notifyMu.Lock()
				defer notifyMu.Unlock()
				return sendNotify
			}

			if tt.emptyLive {
				fn := ensureNotify()
				emitFakeCommands(fn, "0-empty", nil)
				waitWarmCond(t, 2*time.Second, "0-empty commands revision recorded", func() bool {
					_, rev := srv.acpMgr.CachedAvailableCommandsWithRev("0-empty")
					return rev > 0
				})
			}
			if tt.live {
				fn := ensureNotify()
				emitFakeCommands(fn, "z-live", liveZetaCmds)
				emitFakeCommands(fn, "a-live", liveAlphaCmds)
				waitWarmCond(t, 2*time.Second, "live commands cached", func() bool {
					return len(srv.acpMgr.CachedAvailableCommands("a-live")) == 1 &&
						len(srv.acpMgr.CachedAvailableCommands("z-live")) == 1
				})
			}
			if tt.warmLive {
				fn := ensureNotify()
				emitFakeCommands(fn, "z-warm", warmLiveCmds)
				waitWarmCond(t, 2*time.Second, "warm live commands cached", func() bool {
					return len(srv.acpMgr.CachedAvailableCommands("z-warm")) == 1
				})
			}
			// Set persisted fixture after synthetic emits so onACPUpdate does not overwrite tt.persisted.
			if err := srv.store.SaveAvailableCommandsTemplate(ctx, tt.persisted); err != nil {
				t.Fatal(err)
			}

			srv.warmPool.mu.Lock()
			srv.warmPool.slots = tt.slots
			srv.warmPool.enabled = !tt.disabled
			srv.warmPool.mu.Unlock()
			if tt.nilPool {
				srv.warmPool = nil
			}

			spawns := fake.getSpawnCount(acp.PoolStandard)
			for range 6 {
				got, present := infoAvailableCommands(t, srv, token)
				if wantPresent := len(tt.want) > 0; present != wantPresent {
					t.Fatalf("available_commands present = %v, want %v (got %#v)", present, wantPresent, got)
				}
				requireAvailableCommands(t, got, tt.want)
			}
			if got := fake.getSpawnCount(acp.PoolStandard); got != spawns {
				t.Fatalf("info spawned ACP: count %d, previously %d", got, spawns)
			}
			if got := fake.getSpawnCount(acp.PoolSandbox); got != 0 {
				t.Fatalf("info spawned sandbox ACP: count %d", got)
			}
		})
	}
}

func TestAvailableCommandsTemplatePersistedAcrossRestartAndCloneSafe(t *testing.T) {
	srv, token, fake := newConfigTemplateTestServer(t)
	ctx := context.Background()
	want := fixtureCommands("alpha", "beta")

	if err := srv.store.SaveAvailableCommandsTemplate(ctx, want); err != nil {
		t.Fatal(err)
	}
	// Saving config_template independently must leave available_commands untouched.
	if err := srv.store.SaveConfigTemplate(ctx, acp.NewSessionConfigTemplate(configTemplateMeta("cfg"))); err != nil {
		t.Fatal(err)
	}

	srv.warmPool.mu.Lock()
	srv.warmPool.slots = []*warmSlot{{
		state:     warmStateReady,
		sessionID: "warm-clone",
		meta:      &acp.SessionMeta{SessionID: "warm-clone", AvailableCommands: fixtureCommands("warm-only")},
	}}
	srv.warmPool.mu.Unlock()
	warmCopy := srv.warmPool.AvailableCommandsTemplate()
	warmCopy[0].Name = "mutated"
	requireAvailableCommands(t, srv.warmPool.AvailableCommandsTemplate(), fixtureCommands("warm-only"))

	fresh := New(Options{Config: srv.cfg, Store: srv.store, ProcessFactory: fake.factory()})
	t.Cleanup(fresh.Shutdown)
	if got := fresh.warmPool.AvailableCommandsTemplate(); got != nil {
		t.Fatalf("fresh warmPool template = %#v, want nil", got)
	}
	if got := fresh.acpMgr.CachedAvailableCommandsTemplate(); got != nil {
		t.Fatalf("fresh acpMgr template = %#v, want nil", got)
	}
	body := configTemplateHTTP(t, fresh, token, http.MethodGet, "/api/v1/info", "", http.StatusOK)
	got, present := decodeOptionalAvailableCommands(t, body)
	if !present {
		t.Fatal("expected top-level available_commands on fresh server /api/v1/info")
	}
	requireAvailableCommands(t, got, want)

	// SessionConfigTemplate JSON shape remains untouched (no nested available_commands key).
	var top struct {
		ConfigTemplate map[string]json.RawMessage `json:"config_template"`
	}
	if err := json.Unmarshal(body, &top); err != nil {
		t.Fatal(err)
	}
	if _, nested := top.ConfigTemplate["available_commands"]; nested {
		t.Fatalf("unexpected nested available_commands in config_template: %s", body)
	}
	if fake.getSpawnCount(acp.PoolStandard) != 0 {
		t.Fatal("persisted fallback spawned ACP")
	}
}

func TestWarmSlotAsyncAvailableCommandsPersistsWithoutLeak(t *testing.T) {
	fake := newWarmFakeACP()
	var (
		notifyMu   sync.Mutex
		sendNotify func(string, any)
	)
	fake.onNewFn = func(_, _, _ string, _ []string, fn func(string, any)) *acp.RPCError {
		notifyMu.Lock()
		sendNotify = fn
		notifyMu.Unlock()
		return nil
	}
	ts, srv, token, _ := setupWarmPoolTestEnv(
		t,
		config.WarmPoolConfig{InitialIdle: intPtr(1), MinIdle: intPtr(0), MaxOverflow: intPtr(1)},
		[]string{"p1"},
		fake,
		nil,
		false,
	)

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
	waitWarmCond(t, 5*time.Second, "warm slot ready", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})
	if cmds, present := infoAvailableCommands(t, srv, token); present || len(cmds) != 0 {
		t.Fatalf("expected omitted available_commands before async update, got present=%v cmds=%#v", present, cmds)
	}

	srv.warmPool.mu.Lock()
	warmID := srv.warmPool.slots[0].sessionID
	srv.warmPool.mu.Unlock()
	notifyMu.Lock()
	fn := sendNotify
	notifyMu.Unlock()

	want := []acp.AvailableCommand{
		{Name: "alpha", Description: "Alpha command"},
		{Name: "beta", Description: "Beta command"},
	}
	emitFakeCommands(fn, warmID, []acp.AvailableCommand{
		{Name: " /alpha ", Description: " Alpha command "},
		{Name: "ALPHA", Description: "duplicate"},
		{Name: "beta", Description: "Beta command"},
	})

	ctx := context.Background()
	waitWarmCond(t, 5*time.Second, "warm async available_commands persisted", func() bool {
		saved, err := srv.store.GetAvailableCommandsTemplate(ctx)
		return err == nil && reflect.DeepEqual(saved, want)
	})
	got, present := infoAvailableCommands(t, srv, token)
	if !present {
		t.Fatal("expected available_commands on /api/v1/info from live warm slot")
	}
	requireAvailableCommands(t, got, want)

	// Confirm sl.meta remained unfrozen/empty while live lookup still succeeded.
	srv.warmPool.mu.Lock()
	metaCmdsLen := len(srv.warmPool.slots[0].meta.AvailableCommands)
	srv.warmPool.mu.Unlock()
	if metaCmdsLen != 0 {
		t.Fatalf("expected frozen warm slot meta to have 0 commands, got %d", metaCmdsLen)
	}

	// An empty async update must NOT wipe the previously persisted fallback template.
	emitFakeCommands(fn, warmID, nil)
	waitWarmCond(t, 5*time.Second, "empty commands update observed by manager", func() bool {
		cmds, rev := srv.acpMgr.CachedAvailableCommandsWithRev(warmID)
		return rev >= 2 && len(cmds) == 0
	})
	saved, err := srv.store.GetAvailableCommandsTemplate(ctx)
	if err != nil {
		t.Fatal(err)
	}
	requireAvailableCommands(t, saved, want)

	// Warm slot isolation: no orphan SQLite events or WebSocket broadcasts.
	events, err := srv.store.ListSessionEvents(ctx, warmID, 0, 50)
	if err != nil || len(events) != 0 {
		t.Fatalf("expected 0 session events for warm slot, got %+v (err=%v)", events, err)
	}
	if seq, err := srv.store.LatestSeq(ctx); err != nil {
		t.Fatalf("LatestSeq failed: %v", err)
	} else if seq > 0 {
		allEvents, err := srv.store.ListEventsAfter(ctx, 0, 100)
		if err != nil {
			t.Fatalf("ListEventsAfter failed: %v", err)
		}
		for _, ev := range allEvents {
			if ev.SessionID == warmID || ev.Type == "session.update" || ev.Type == "session.created" {
				t.Fatalf("leaked persisted event for unclaimed warm slot: %+v", ev)
			}
		}
	}
	time.Sleep(40 * time.Millisecond)
	for len(wsUpdates) > 0 {
		ev := <-wsUpdates
		if ev.Type == "session.update" {
			t.Fatalf("leaked WS session.update for unclaimed warm slot: %+v", ev)
		}
	}
}

func TestOnACPUpdateAvailableCommandsSkipsRetiredAndEphemeral(t *testing.T) {
	srv, _, _ := newConfigTemplateTestServer(t)
	ctx := context.Background()

	srv.acpRewindMu.Lock()
	srv.markRetiredACPSession("retired-sess")
	srv.acpRewindMu.Unlock()

	ephemeralHits := 0
	srv.registerEphemeralACP("btw-sess", func(upd *acp.NormalizedUpdate) {
		ephemeralHits++
	})

	srv.onACPUpdate(acp.PoolStandard, &acp.NormalizedUpdate{
		SessionID:         "retired-sess",
		Kind:              "available_commands",
		AvailableCommands: fixtureCommands("should-not-save-retired"),
	})
	srv.onACPUpdate(acp.PoolStandard, &acp.NormalizedUpdate{
		SessionID:         "btw-sess",
		Kind:              "available_commands",
		AvailableCommands: fixtureCommands("should-not-save-ephemeral"),
	})
	if ephemeralHits != 1 {
		t.Fatalf("ephemeral listener calls = %d, want 1", ephemeralHits)
	}
	saved, err := srv.store.GetAvailableCommandsTemplate(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if saved != nil {
		t.Fatalf("expected nil saved commands template, got %#v", saved)
	}
}

func TestAvailableCommandsTemplateStoredJSONAndWarnings(t *testing.T) {
	for _, tt := range []struct {
		name    string
		value   string
		want    []acp.AvailableCommand
		wantErr bool
	}{
		{name: "invalid JSON", value: "{", wantErr: true},
		{name: "empty array", value: `[]`},
		{name: "null", value: `null`},
		{name: "blank entries", value: `[{"name":"   "},{"name":"/"},{"name":"/  "}]`},
		{
			name:  "normalized and deduplicated",
			value: `[{"name":" /First ","description":" desc 1 "},{"name":"first","description":"dup"},{"name":"second","description":"desc 2"}]`,
			want: []acp.AvailableCommand{
				{Name: "First", Description: "desc 1"},
				{Name: "second", Description: "desc 2"},
			},
		},
	} {
		t.Run(tt.name, func(t *testing.T) {
			srv, token, _ := newConfigTemplateTestServer(t)
			db, err := sql.Open("sqlite", filepath.Join(srv.cfg.Storage.DataDir, "bridge.db"))
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() {
				if err := db.Close(); err != nil {
					t.Error(err)
				}
			})
			if _, err := db.ExecContext(
				context.Background(),
				`INSERT INTO bridge_preferences (key, value, updated_at) VALUES (?, ?, ?);`,
				"session_available_commands_template", tt.value, "fixture-time",
			); err != nil {
				t.Fatal(err)
			}
			got, err := srv.store.GetAvailableCommandsTemplate(context.Background())
			if (err != nil) != tt.wantErr {
				t.Fatalf("GetAvailableCommandsTemplate error = %v, wantErr %v", err, tt.wantErr)
			}
			requireAvailableCommands(t, got, tt.want)

			var logs bytes.Buffer
			srv.logger = slog.New(slog.NewTextHandler(&logs, nil))
			infoGot, present := infoAvailableCommands(t, srv, token)
			if wantPresent := len(tt.want) > 0; present != wantPresent {
				t.Fatalf("info present = %v, want %v", present, wantPresent)
			}
			requireAvailableCommands(t, infoGot, tt.want)
			if tt.wantErr && !strings.Contains(logs.String(), "read available commands template failed") {
				t.Fatalf("expected warning log, got: %s", logs.String())
			}
		})
	}

	t.Run("empty save preserves existing", func(t *testing.T) {
		srv, _, _ := newConfigTemplateTestServer(t)
		ctx := context.Background()
		want := fixtureCommands("keep-me")
		if err := srv.store.SaveAvailableCommandsTemplate(ctx, want); err != nil {
			t.Fatal(err)
		}
		for _, empty := range [][]acp.AvailableCommand{nil, {}, {{Name: "  "}, {Name: "/"}}} {
			if err := srv.store.SaveAvailableCommandsTemplate(ctx, empty); err != nil {
				t.Fatal(err)
			}
		}
		got, err := srv.store.GetAvailableCommandsTemplate(ctx)
		if err != nil {
			t.Fatal(err)
		}
		requireAvailableCommands(t, got, want)
	})

	t.Run("closed store logs warnings", func(t *testing.T) {
		srv, _, _ := newConfigTemplateTestServer(t)
		var logs bytes.Buffer
		srv.logger = slog.New(slog.NewTextHandler(&logs, nil))
		if err := srv.store.Close(); err != nil {
			t.Fatal(err)
		}
		ctx := context.Background()
		srv.persistAvailableCommandsTemplate(ctx, "sess-1", fixtureCommands("alpha"))
		if !strings.Contains(logs.String(), "persist available commands template failed") {
			t.Fatalf("expected persist warning, got: %s", logs.String())
		}
		if got := srv.resolveAvailableCommandsTemplate(ctx); got != nil {
			t.Fatalf("expected nil on read failure, got %#v", got)
		}
		if !strings.Contains(logs.String(), "read available commands template failed") {
			t.Fatalf("expected read warning, got: %s", logs.String())
		}
	})
}

func TestPrewarmSessionAvailableCommands(t *testing.T) {
	srv, token, fake := newConfigTemplateTestServer(t)
	ctx := context.Background()

	body := configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions/prewarm", `{}`, http.StatusAccepted)
	if cmds, present := decodeOptionalAvailableCommands(t, body); present || len(cmds) != 0 {
		t.Fatalf("expected omitted available_commands on empty prewarm, got present=%v cmds=%#v", present, cmds)
	}

	saved := fixtureCommands("saved-cmd")
	if err := srv.store.SaveAvailableCommandsTemplate(ctx, saved); err != nil {
		t.Fatal(err)
	}
	body = configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions/prewarm", `{}`, http.StatusAccepted)
	got, present := decodeOptionalAvailableCommands(t, body)
	if !present {
		t.Fatal("expected available_commands on prewarm from persisted fallback")
	}
	requireAvailableCommands(t, got, saved)

	warmCmds := fixtureCommands("warm-cmd")
	srv.warmPool.mu.Lock()
	srv.warmPool.slots = []*warmSlot{{
		state:     warmStateReady,
		sessionID: "warm-1",
		meta:      &acp.SessionMeta{SessionID: "warm-1", AvailableCommands: warmCmds},
	}}
	srv.warmPool.mu.Unlock()
	body = configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions/prewarm", `{}`, http.StatusAccepted)
	got, present = decodeOptionalAvailableCommands(t, body)
	if !present {
		t.Fatal("expected available_commands on prewarm from ready warm slot")
	}
	requireAvailableCommands(t, got, warmCmds)

	if fake.getSpawnCount(acp.PoolStandard) != 0 {
		t.Fatalf("prewarm unexpectedly spawned ACP with disabled pool: %d", fake.getSpawnCount(acp.PoolStandard))
	}
}

func TestAvailableCommandsTemplateSessionLifecycle(t *testing.T) {
	srv, token, fake := newConfigTemplateTestServer(t)
	ctx := context.Background()

	clearSaved := func() {
		t.Helper()
		db, err := sql.Open("sqlite", filepath.Join(srv.cfg.Storage.DataDir, "bridge.db"))
		if err != nil {
			t.Fatal(err)
		}
		defer db.Close()
		if _, err := db.ExecContext(ctx, `DELETE FROM bridge_preferences WHERE key = ?;`, "session_available_commands_template"); err != nil {
			t.Fatal(err)
		}
	}

	var (
		notifyMu   sync.Mutex
		sendNotify func(string, any)
	)
	fake.onNewFn = func(_, _, sid string, _ []string, fn func(string, any)) *acp.RPCError {
		notifyMu.Lock()
		sendNotify = fn
		notifyMu.Unlock()
		emitFakeCommands(fn, sid, fixtureCommands("created-cmd"))
		return nil
	}

	// 1. Create session persists commands returned by the created session.
	createBody := configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions", `{}`, http.StatusCreated)
	var created struct {
		SessionID string `json:"session_id"`
	}
	if err := json.Unmarshal(createBody, &created); err != nil {
		t.Fatal(err)
	}
	got, err := srv.store.GetAvailableCommandsTemplate(ctx)
	if err != nil {
		t.Fatal(err)
	}
	requireAvailableCommands(t, got, fixtureCommands("created-cmd"))

	// 2. Activate session re-persists cached non-empty commands if preference row was absent.
	clearSaved()
	configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions/"+created.SessionID+"/activate", `{}`, http.StatusOK)
	got, err = srv.store.GetAvailableCommandsTemplate(ctx)
	if err != nil {
		t.Fatal(err)
	}
	requireAvailableCommands(t, got, fixtureCommands("created-cmd"))

	// 3. Patch session config re-persists cached non-empty commands if preference row was absent.
	clearSaved()
	configTemplateHTTP(t, srv, token, http.MethodPatch, "/api/v1/sessions/"+created.SessionID+"/config", `{"model":"model-fast"}`, http.StatusOK)
	got, err = srv.store.GetAvailableCommandsTemplate(ctx)
	if err != nil {
		t.Fatal(err)
	}
	requireAvailableCommands(t, got, fixtureCommands("created-cmd"))

	// 4. Subsequent lifecycle call with empty cached commands does not erase persisted template.
	notifyMu.Lock()
	fn := sendNotify
	notifyMu.Unlock()
	emitFakeCommands(fn, created.SessionID, nil)
	waitWarmCond(t, 2*time.Second, "session commands cleared", func() bool {
		cmds, rev := srv.acpMgr.CachedAvailableCommandsWithRev(created.SessionID)
		return rev >= 2 && len(cmds) == 0
	})
	configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions/"+created.SessionID+"/activate", `{}`, http.StatusOK)
	got, err = srv.store.GetAvailableCommandsTemplate(ctx)
	if err != nil {
		t.Fatal(err)
	}
	requireAvailableCommands(t, got, fixtureCommands("created-cmd"))
}
