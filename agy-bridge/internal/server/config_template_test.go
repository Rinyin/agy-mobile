package server

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"reflect"
	"strings"
	"testing"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

func configTemplateMeta(id string) *acp.SessionMeta {
	return &acp.SessionMeta{
		SessionID: id,
		ConfigOptions: []acp.ConfigOption{{
			ID: "fixture-option", Name: id, Type: "select", CurrentValue: id,
			Options: []acp.ConfigOptionChoice{{Value: id, Label: id}},
		}},
		Modes:         []acp.ModeOption{{ID: id + "-mode", Name: id}},
		CurrentModeID: id + "-mode",
	}
}

func newConfigTemplateTestServer(t *testing.T) (*Server, string, *warmFakeACP) {
	t.Helper()
	fake := newWarmFakeACP()
	_, srv, token, _ := setupWarmPoolTestEnv(t,
		config.WarmPoolConfig{Enabled: boolPtr(false)}, nil, fake, nil, false,
	)
	p := srv.warmPool
	t.Cleanup(func() {
		p.mu.Lock()
		p.slots = nil
		p.mu.Unlock()
		p.cancel()
		p.closeCancel()
	})
	return srv, token, fake
}

func configTemplateHTTP(t *testing.T, srv *Server, token, method, path, body string, status int) []byte {
	t.Helper()
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	srv.Handler().ServeHTTP(rec, req)
	if rec.Code != status {
		t.Fatalf("%s %s: status %d, want %d: %s", method, path, rec.Code, status, rec.Body.String())
	}
	return rec.Body.Bytes()
}

func infoConfigTemplate(t *testing.T, srv *Server, token string) *acp.SessionConfigTemplate {
	t.Helper()
	body := configTemplateHTTP(t, srv, token, http.MethodGet, "/api/v1/info", "", http.StatusOK)
	var fields map[string]json.RawMessage
	if err := json.Unmarshal(body, &fields); err != nil {
		t.Fatal(err)
	}
	raw, ok := fields["config_template"]
	if !ok {
		return nil
	}
	var tpl *acp.SessionConfigTemplate
	if err := json.Unmarshal(raw, &tpl); err != nil {
		t.Fatal(err)
	}
	if tpl == nil || tpl.ConfigOptions == nil || tpl.Modes == nil {
		t.Fatalf("config_template contains null slices or is null: %s", raw)
	}
	return tpl
}

func requireConfigTemplate(t *testing.T, got, want *acp.SessionConfigTemplate) {
	t.Helper()
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("config template = %#v, want %#v", got, want)
	}
}

func TestInfoConfigTemplatePriority(t *testing.T) {
	warm := configTemplateMeta("warm")
	saved := acp.NewSessionConfigTemplate(configTemplateMeta("saved"))
	ready := func(meta *acp.SessionMeta) *warmSlot {
		return &warmSlot{state: warmStateReady, meta: meta}
	}
	tests := []struct {
		name      string
		slots     []*warmSlot
		live      bool
		emptyLive bool
		persisted *acp.SessionConfigTemplate
		want      string
		disabled  bool
		nilPool   bool
	}{
		{name: "warm before live and persisted", slots: []*warmSlot{ready(warm)}, live: true, persisted: saved, want: "warm"},
		{name: "first ready slot", slots: []*warmSlot{ready(warm), ready(configTemplateMeta("later"))}, want: "warm"},
		{name: "sorted live before persisted", live: true, persisted: saved, want: "live"},
		{name: "empty live entry skipped", live: true, emptyLive: true, want: "live"},
		{name: "persisted fallback", persisted: saved, want: "saved"},
		{name: "claimed skipped", slots: []*warmSlot{{state: warmStateReady, meta: warm, claimed: true}}, live: true, want: "live"},
		{name: "evicted skipped", slots: []*warmSlot{{state: warmStateReady, meta: warm, evicted: true}}, persisted: saved, want: "saved"},
		{name: "warming skipped", slots: []*warmSlot{{state: warmStateWarming, meta: warm}}, persisted: saved, want: "saved"},
		{name: "nil metadata skipped", slots: []*warmSlot{ready(nil), ready(warm)}, want: "warm"},
		{name: "empty ready skipped", slots: []*warmSlot{ready(&acp.SessionMeta{}), ready(warm)}, want: "warm"},
		{name: "none omitted"},
		{name: "empty sources omitted", slots: []*warmSlot{ready(&acp.SessionMeta{})}, emptyLive: true, persisted: &acp.SessionConfigTemplate{}},
		{name: "disabled pool never starts", disabled: true},
		{name: "nil pool", nilPool: true, persisted: saved, want: "saved"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			srv, token, fake := newConfigTemplateTestServer(t)
			ctx := context.Background()
			if err := srv.store.SaveConfigTemplate(ctx, tt.persisted); err != nil {
				t.Fatal(err)
			}
			if tt.emptyLive {
				if _, err := srv.acpMgr.ActivateSession(ctx, "0-empty", srv.cfg.DefaultWorkspaceDir(), acp.PoolStandard, false); err != nil {
					t.Fatal(err)
				}
			}
			var live *acp.SessionConfigTemplate
			if tt.live {
				meta, _, err := srv.acpMgr.NewSessionInPoolWithGen(ctx, acp.PoolStandard, srv.cfg.DefaultWorkspaceDir(), nil)
				if err != nil {
					t.Fatal(err)
				}
				choices := meta.ConfigOptions[0].Options
				if _, err := srv.acpMgr.SetConfig(ctx, "z-live", choices[0].Value, "", ""); err != nil {
					t.Fatal(err)
				}
				first, err := srv.acpMgr.SetConfig(ctx, "a-live", choices[1].Value, "", "")
				if err != nil {
					t.Fatal(err)
				}
				live = acp.NewSessionConfigTemplate(first)
			}
			srv.warmPool.mu.Lock()
			srv.warmPool.slots = tt.slots
			srv.warmPool.enabled = !tt.disabled
			srv.warmPool.mu.Unlock()
			if tt.nilPool {
				srv.warmPool = nil
			}
			var want *acp.SessionConfigTemplate
			switch tt.want {
			case "warm":
				want = acp.NewSessionConfigTemplate(warm)
			case "live":
				want = live
			case "saved":
				want = saved
			}
			spawns := fake.getSpawnCount(acp.PoolStandard)
			for range 8 {
				requireConfigTemplate(t, infoConfigTemplate(t, srv, token), want)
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

func TestConfigTemplateCloneImmutability(t *testing.T) {
	for _, source := range []string{"warm", "live"} {
		for _, clone := range []bool{false, true} {
			t.Run(source+map[bool]string{false: "/accessor", true: "/clone"}[clone], func(t *testing.T) {
				srv, _, _ := newConfigTemplateTestServer(t)
				var get func() *acp.SessionConfigTemplate
				var original func() *acp.SessionMeta
				if source == "warm" {
					meta := configTemplateMeta("warm")
					srv.warmPool.slots = []*warmSlot{{state: warmStateReady, meta: meta}}
					get = srv.warmPool.ConfigTemplate
					original = func() *acp.SessionMeta { return meta }
				} else {
					meta, _, err := srv.acpMgr.NewSessionInPoolWithGen(context.Background(), acp.PoolStandard, srv.cfg.DefaultWorkspaceDir(), nil)
					if err != nil {
						t.Fatal(err)
					}
					get = srv.acpMgr.CachedConfigTemplate
					original = func() *acp.SessionMeta { return srv.acpMgr.CachedSessionMeta(meta.SessionID) }
				}
				want := acp.NewSessionConfigTemplate(original())
				tpl := get()
				if clone {
					tpl = tpl.Clone()
				}
				tpl.ConfigOptions[0].Name = "changed"
				tpl.ConfigOptions[0].Options[0].Label = "changed"
				tpl.Modes[0].Name = "changed"
				tpl.CurrentModeID = "changed"
				requireConfigTemplate(t, get(), want)
				requireConfigTemplate(t, acp.NewSessionConfigTemplate(original()), want)
			})
		}
	}
}

func TestConfigTemplateEmptySlices(t *testing.T) {
	for _, tt := range []struct {
		name string
		meta *acp.SessionMeta
	}{
		{name: "nil"},
		{name: "empty", meta: &acp.SessionMeta{}},
		{name: "current mode only", meta: &acp.SessionMeta{CurrentModeID: "fixture-mode"}},
		{name: "options only", meta: &acp.SessionMeta{ConfigOptions: configTemplateMeta("options").ConfigOptions}},
		{name: "modes only", meta: &acp.SessionMeta{Modes: configTemplateMeta("modes").Modes}},
	} {
		t.Run(tt.name, func(t *testing.T) {
			tpl := acp.NewSessionConfigTemplate(tt.meta)
			if tt.meta == nil || (len(tt.meta.ConfigOptions) == 0 && len(tt.meta.Modes) == 0) {
				if tpl != nil {
					t.Fatalf("empty metadata returned %#v", tpl)
				}
				return
			}
			if tpl.ConfigOptions == nil || tpl.Modes == nil {
				t.Fatalf("nil template slice: %#v", tpl)
			}
			requireConfigTemplate(t, tpl.Clone(), tpl)
		})
	}
	if (*acp.SessionConfigTemplate)(nil).Clone() != nil || (*warmPool)(nil).ConfigTemplate() != nil {
		t.Fatal("nil receiver returned a template")
	}
	empty := (&acp.SessionConfigTemplate{}).Clone()
	if empty.ConfigOptions == nil || empty.Modes == nil {
		t.Fatal("empty clone contains nil slices")
	}
}

func TestConfigTemplatePersistence(t *testing.T) {
	meta := configTemplateMeta("saved")
	for _, tt := range []struct {
		name string
		tpl  *acp.SessionConfigTemplate
	}{
		{name: "full", tpl: acp.NewSessionConfigTemplate(meta)},
		{name: "options only", tpl: &acp.SessionConfigTemplate{ConfigOptions: meta.ConfigOptions}},
		{name: "modes only", tpl: &acp.SessionConfigTemplate{Modes: meta.Modes, CurrentModeID: meta.CurrentModeID}},
	} {
		t.Run(tt.name, func(t *testing.T) {
			srv, token, fake := newConfigTemplateTestServer(t)
			ctx := context.Background()
			got, err := srv.store.GetConfigTemplate(ctx)
			if err != nil {
				t.Fatal(err)
			}
			requireConfigTemplate(t, got, nil)
			want := tt.tpl.Clone()
			before := *tt.tpl
			if err := srv.store.SaveConfigTemplate(ctx, tt.tpl); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(*tt.tpl, before) {
				t.Fatal("save mutated its input")
			}
			for _, empty := range []*acp.SessionConfigTemplate{nil, {}, {CurrentModeID: "fixture-mode"}} {
				if err := srv.store.SaveConfigTemplate(ctx, empty); err != nil {
					t.Fatal(err)
				}
			}
			for range 2 {
				got, err := srv.store.GetConfigTemplate(ctx)
				if err != nil {
					t.Fatal(err)
				}
				requireConfigTemplate(t, got, want)
				if len(got.ConfigOptions) > 0 {
					got.ConfigOptions[0].Options[0].Label = "changed"
				}
				if len(got.Modes) > 0 {
					got.Modes[0].Name = "changed"
				}
			}
			fresh := New(Options{Config: srv.cfg, Store: srv.store, ProcessFactory: fake.factory()})
			t.Cleanup(fresh.Shutdown)
			requireConfigTemplate(t, fresh.acpMgr.CachedConfigTemplate(), nil)
			requireConfigTemplate(t, fresh.warmPool.ConfigTemplate(), nil)
			requireConfigTemplate(t, infoConfigTemplate(t, fresh, token), want)
			if fake.getSpawnCount(acp.PoolStandard) != 0 {
				t.Fatal("persisted fallback spawned ACP")
			}
		})
	}
}

func TestConfigTemplateStoredJSON(t *testing.T) {
	for _, tt := range []struct {
		name    string
		value   string
		want    *acp.SessionConfigTemplate
		wantErr bool
	}{
		{name: "invalid JSON", value: "{", wantErr: true},
		{name: "empty", value: `{}`},
		{name: "null slices", value: `{"config_options":null,"modes":null}`},
		{name: "normalize options", value: `{"modes":[{"id":"fixture-mode","name":"Fixture"}]}`, want: &acp.SessionConfigTemplate{
			ConfigOptions: []acp.ConfigOption{}, Modes: []acp.ModeOption{{ID: "fixture-mode", Name: "Fixture"}},
		}},
		{name: "normalize modes", value: `{"config_options":[{"id":"fixture-option","name":"Fixture","options":[]}]}`, want: &acp.SessionConfigTemplate{
			ConfigOptions: []acp.ConfigOption{{ID: "fixture-option", Name: "Fixture", Options: []acp.ConfigOptionChoice{}}}, Modes: []acp.ModeOption{},
		}},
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
			if _, err := db.ExecContext(context.Background(),
				`INSERT INTO bridge_preferences (key, value, updated_at) VALUES (?, ?, ?);`,
				"session_config_template", tt.value, "fixture-time",
			); err != nil {
				t.Fatal(err)
			}
			got, err := srv.store.GetConfigTemplate(context.Background())
			if (err != nil) != tt.wantErr {
				t.Fatalf("GetConfigTemplate error = %v, want error %v", err, tt.wantErr)
			}
			requireConfigTemplate(t, got, tt.want)
			var logs bytes.Buffer
			srv.logger = slog.New(slog.NewTextHandler(&logs, nil))
			requireConfigTemplate(t, infoConfigTemplate(t, srv, token), tt.want)
			if tt.wantErr && !strings.Contains(logs.String(), "read config template failed") {
				t.Fatalf("missing warning: %s", logs.String())
			}
		})
	}
}

func TestConfigTemplateSessionLifecycle(t *testing.T) {
	for _, tt := range []struct {
		name  string
		kind  string
		empty bool
		alias bool
	}{
		{name: "create", kind: "create"},
		{name: "activate", kind: "activate"},
		{name: "patch", kind: "patch"},
		{name: "ACP delta", kind: "delta"},
		{name: "backing ACP delta", kind: "delta", alias: true},
		{name: "empty activation preserves", kind: "activate", empty: true},
		{name: "empty patch preserves", kind: "patch", empty: true},
		{name: "empty ACP delta preserves", kind: "delta", empty: true},
	} {
		t.Run(tt.name, func(t *testing.T) {
			srv, token, _ := newConfigTemplateTestServer(t)
			ctx := context.Background()
			want := acp.NewSessionConfigTemplate(configTemplateMeta("previous"))
			if err := srv.store.SaveConfigTemplate(ctx, want); err != nil {
				t.Fatal(err)
			}
			var meta *acp.SessionMeta
			sessionID := "fixture-empty"
			if tt.kind != "create" {
				meta = &acp.SessionMeta{SessionID: sessionID}
				if !tt.empty {
					var err error
					meta, _, err = srv.acpMgr.NewSessionInPoolWithGen(ctx, acp.PoolStandard, srv.cfg.DefaultWorkspaceDir(), nil)
					if err != nil {
						t.Fatal(err)
					}
					sessionID = meta.SessionID
				}
				sess := store.Session{SessionID: sessionID, Cwd: srv.cfg.DefaultWorkspaceDir(), Pool: acp.PoolStandard}
				if tt.alias {
					sessionID = "fixture-logical"
					sess.SessionID, sess.ACPSessionID = sessionID, meta.SessionID
					srv.bindACPSessionAlias(sessionID, meta.SessionID, "")
				}
				if err := srv.store.UpsertSession(ctx, sess); err != nil {
					t.Fatal(err)
				}
				srv.markACPSessionCommitted(sessionID, meta.SessionID)
			}
			var body []byte
			switch tt.kind {
			case "create":
				body = configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions", `{}`, http.StatusCreated)
				var fields map[string]json.RawMessage
				if err := json.Unmarshal(body, &fields); err != nil {
					t.Fatal(err)
				}
				if _, ok := fields["config_template"]; ok {
					t.Fatal("session creation response contract changed")
				}
			case "activate":
				body = configTemplateHTTP(t, srv, token, http.MethodPost, "/api/v1/sessions/"+sessionID+"/activate", `{}`, http.StatusOK)
			case "patch":
				request := `{}`
				if !tt.empty {
					data, err := json.Marshal(map[string]string{"model": meta.ConfigOptions[0].Options[1].Value})
					if err != nil {
						t.Fatal(err)
					}
					request = string(data)
				}
				body = configTemplateHTTP(t, srv, token, http.MethodPatch, "/api/v1/sessions/"+sessionID+"/config", request, http.StatusOK)
			case "delta":
				srv.onACPUpdate(acp.PoolStandard, &acp.NormalizedUpdate{
					SessionID: meta.SessionID, Kind: "config", HasConfigDelta: true, CurrentModeID: meta.CurrentModeID,
				})
				if !tt.empty {
					want = acp.NewSessionConfigTemplate(meta)
				}
			}
			if body != nil && !tt.empty {
				var response acp.SessionConfigTemplate
				if err := json.Unmarshal(body, &response); err != nil {
					t.Fatal(err)
				}
				want = response.Clone()
				if len(want.ConfigOptions) == 0 && len(want.Modes) == 0 {
					t.Fatal("lifecycle fixture returned no configuration")
				}
			}
			got, err := srv.store.GetConfigTemplate(ctx)
			if err != nil {
				t.Fatal(err)
			}
			requireConfigTemplate(t, got, want)
		})
	}
}

func TestConfigTemplateWarnings(t *testing.T) {
	srv, _, _ := newConfigTemplateTestServer(t)
	var logs bytes.Buffer
	srv.logger = slog.New(slog.NewTextHandler(&logs, nil))
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	srv.persistConfigTemplate(ctx, configTemplateMeta("fixture"))
	if !strings.Contains(logs.String(), "persist config template failed") {
		t.Fatalf("missing persistence warning: %s", logs.String())
	}
	logs.Reset()
	requireConfigTemplate(t, srv.resolveConfigTemplate(ctx), nil)
	if !strings.Contains(logs.String(), "read config template failed") {
		t.Fatalf("missing read warning: %s", logs.String())
	}
}

func TestConfigTemplateHealthAndAuthentication(t *testing.T) {
	srv, _, fake := newConfigTemplateTestServer(t)
	if err := srv.store.SaveConfigTemplate(context.Background(), acp.NewSessionConfigTemplate(configTemplateMeta("saved"))); err != nil {
		t.Fatal(err)
	}
	srv.warmPool.slots = []*warmSlot{{state: warmStateReady, meta: configTemplateMeta("warm")}}
	body := configTemplateHTTP(t, srv, "", http.MethodGet, "/api/v1/health", "", http.StatusOK)
	if got := strings.TrimSpace(string(body)); got != `{"status":"ok"}` {
		t.Fatalf("health response changed: %s", body)
	}
	configTemplateHTTP(t, srv, "", http.MethodGet, "/api/v1/info", "", http.StatusUnauthorized)
	if fake.getSpawnCount(acp.PoolStandard) != 0 {
		t.Fatal("health or unauthenticated info spawned ACP")
	}
}
