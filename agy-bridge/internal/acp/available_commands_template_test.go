package acp

import (
	"context"
	"encoding/json"
	"io"
	"reflect"
	"testing"
)

func TestNormalizeAvailableCommands(t *testing.T) {
	got := NormalizeAvailableCommands([]AvailableCommand{
		{Name: "  /Alpha ", Description: "  first alpha  "},
		{Name: "alpha", Description: "duplicate lower"},
		{Name: "/ALPHA", Description: "duplicate upper"},
		{Name: "   ", Description: "blank"},
		{Name: "/", Description: "slash only"},
		{Name: "/   ", Description: "slash spaces"},
		{Name: "//double", Description: "keeps second slash"},
		{Name: "beta", Description: "second"},
	})
	want := []AvailableCommand{
		{Name: "Alpha", Description: "first alpha"},
		{Name: "/double", Description: "keeps second slash"},
		{Name: "beta", Description: "second"},
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("NormalizeAvailableCommands() = %#v, want %#v", got, want)
	}
	if empty := NormalizeAvailableCommands(nil); empty == nil || len(empty) != 0 {
		t.Fatalf("NormalizeAvailableCommands(nil) = %#v, want empty non-nil slice", empty)
	}
}

func TestCachedAvailableCommandsTemplateOrderAndClone(t *testing.T) {
	h := &lifecycleHarness{}
	m := NewPoolManager(ManagerOptions{ProcessFactory: h.factory})
	defer m.Close()

	if got := m.CachedAvailableCommandsTemplate(); got != nil {
		t.Fatalf("initial template = %#v, want nil", got)
	}
	meta, _, err := m.NewSessionInPoolWithGen(context.Background(), PoolStandard, t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	peer := h.peer(t, 0)
	emit := func(sid string, names ...string) {
		items := make([]map[string]string, 0, len(names))
		for _, name := range names {
			items = append(items, map[string]string{"name": name, "description": name + " desc"})
		}
		params, err := json.Marshal(map[string]any{
			"sessionId": sid,
			"update": map[string]any{
				"sessionUpdate":     "available_commands_update",
				"availableCommands": items,
			},
		})
		if err != nil {
			t.Fatal(err)
		}
		peer.opts.OnNotify("session/update", params)
	}

	emit("0-empty")
	emit("z-session", "zeta")
	emit("a-session", "alpha")
	_ = meta

	want := []AvailableCommand{{Name: "alpha", Description: "alpha desc"}}
	for range 8 {
		got := m.CachedAvailableCommandsTemplate()
		if !reflect.DeepEqual(got, want) {
			t.Fatalf("template = %#v, want %#v", got, want)
		}
		got[0].Name = "mutated"
	}
}

func TestSetConfigPreservesConcurrentAvailableCommands(t *testing.T) {
	configStarted := make(chan struct{})
	releaseConfig := make(chan struct{})
	var notifyFn func(string, json.RawMessage)

	factory := func(pool string, opts RPCOptions) (*RPCClient, error) {
		notifyFn = opts.OnNotify
		input, bridgeInput := io.Pipe()
		bridgeOutput, output := io.Pipe()
		cl := NewPipeRPC(bridgeInput, bridgeOutput, nil, opts)
		go func() {
			defer input.Close()
			defer output.Close()
			dec := json.NewDecoder(input)
			enc := json.NewEncoder(output)
			for {
				var req lifecycleRequest
				if dec.Decode(&req) != nil {
					return
				}
				switch req.Method {
				case "initialize":
					_ = enc.Encode(map[string]any{"jsonrpc": "2.0", "id": req.ID, "result": map[string]any{}})
				case "session/new":
					_ = enc.Encode(map[string]any{
						"jsonrpc": "2.0",
						"id":      req.ID,
						"result": map[string]any{
							"sessionId": "sess-1",
							"configOptions": []map[string]any{{
								"id": "model", "name": "Model", "category": "model", "currentValue": "m1",
								"options": []map[string]any{{"value": "m1", "name": "M1"}, {"value": "m2", "name": "M2"}},
							}},
						},
					})
				case "session/set_config_option":
					close(configStarted)
					<-releaseConfig
					_ = enc.Encode(map[string]any{
						"jsonrpc": "2.0",
						"id":      req.ID,
						"result": map[string]any{
							"configOptions": []map[string]any{{
								"id": "model", "name": "Model", "category": "model", "currentValue": "m2",
								"options": []map[string]any{{"value": "m1", "name": "M1"}, {"value": "m2", "name": "M2"}},
							}},
						},
					})
				default:
					_ = enc.Encode(map[string]any{"jsonrpc": "2.0", "id": req.ID, "result": map[string]any{}})
				}
			}
		}()
		return cl, nil
	}

	m := NewPoolManager(ManagerOptions{ProcessFactory: factory})
	defer m.Close()

	if _, _, err := m.NewSessionInPoolWithGen(context.Background(), PoolStandard, t.TempDir(), nil); err != nil {
		t.Fatal(err)
	}
	done := make(chan *SessionMeta, 1)
	errCh := make(chan error, 1)
	go func() {
		updated, err := m.SetConfig(context.Background(), "sess-1", "m2", "", "")
		if err != nil {
			errCh <- err
			return
		}
		done <- updated
	}()

	<-configStarted
	params, err := json.Marshal(map[string]any{
		"sessionId": "sess-1",
		"update": map[string]any{
			"sessionUpdate":     "available_commands_update",
			"availableCommands": []map[string]string{{"name": "alpha", "description": "Alpha cmd"}},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	notifyFn("session/update", params)
	close(releaseConfig)

	select {
	case err := <-errCh:
		t.Fatalf("SetConfig error: %v", err)
	case updated := <-done:
		want := []AvailableCommand{{Name: "alpha", Description: "Alpha cmd"}}
		if !reflect.DeepEqual(updated.AvailableCommands, want) {
			t.Fatalf("returned AvailableCommands = %#v, want %#v", updated.AvailableCommands, want)
		}
		m.metaMu.RLock()
		stored := cloneAvailableCommands(m.sessionMetas["sess-1"].AvailableCommands)
		m.metaMu.RUnlock()
		if !reflect.DeepEqual(stored, want) {
			t.Fatalf("stored sessionMetas.AvailableCommands = %#v, want %#v", stored, want)
		}
	}
}
