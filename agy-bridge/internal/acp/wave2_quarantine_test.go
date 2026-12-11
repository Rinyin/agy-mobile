package acp

import (
	"context"
	"encoding/json"
	"io"
	"testing"
	"time"
)

func TestSessionNewQuarantinesEmptyAndMalformedResults(t *testing.T) {
	newCustomFactory := func(gate <-chan struct{}, started chan<- struct{}, rawReply map[string]any) ProcessFactory {
		return func(pool string, opts RPCOptions) (*RPCClient, error) {
			input, bridgeInput := io.Pipe()
			bridgeOutput, output := io.Pipe()
			cl := NewPipeRPC(bridgeInput, bridgeOutput, nil, opts)
			go func() {
				defer input.Close()
				defer output.Close()
				dec := json.NewDecoder(input)
				enc := json.NewEncoder(output)
				for {
					var req struct {
						ID     json.RawMessage `json:"id"`
						Method string          `json:"method"`
					}
					if err := dec.Decode(&req); err != nil {
						return
					}
					switch req.Method {
					case "initialize":
						_ = enc.Encode(map[string]any{
							"jsonrpc": "2.0",
							"id":      req.ID,
							"result":  map[string]any{"protocolVersion": 1},
						})
					case "session/new":
						if started != nil {
							select {
							case started <- struct{}{}:
							default:
							}
						}
						if gate != nil {
							<-gate
						}
						resp := map[string]any{
							"jsonrpc": "2.0",
							"id":      req.ID,
						}
						for k, v := range rawReply {
							resp[k] = v
						}
						_ = enc.Encode(resp)
					default:
						_ = enc.Encode(map[string]any{
							"jsonrpc": "2.0",
							"id":      req.ID,
							"result":  map[string]any{},
						})
					}
				}
			}()
			return cl, nil
		}
	}

	t.Run("on_time_empty_object_quarantines", func(t *testing.T) {
		mgr := NewPoolManager(ManagerOptions{
			ProcessFactory: newCustomFactory(nil, nil, map[string]any{"result": map[string]any{}}),
		})
		defer mgr.Close()

		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		if _, _, err := mgr.NewSessionInPoolWithGen(ctx, PoolStandard, t.TempDir(), nil); err == nil {
			t.Fatal("expected error for empty sessionId result")
		}
		if !mgr.IsDiscoveryQuarantined(PoolStandard) {
			t.Fatal("expected discovery pool to be quarantined after on-time empty-ID session/new result")
		}
	})

	t.Run("late_malformed_array_quarantines", func(t *testing.T) {
		gate := make(chan struct{})
		started := make(chan struct{}, 1)
		settled := make(chan string, 2)
		mgr := NewPoolManager(ManagerOptions{
			ProcessFactory: newCustomFactory(gate, started, map[string]any{"result": []any{}}),
			OnCreatesSettled: func(pool string) {
				settled <- pool
			},
		})
		defer mgr.Close()

		callCtx, cancel := context.WithCancel(context.Background())
		errCh := make(chan error, 1)
		go func() {
			_, _, err := mgr.NewSessionInPoolWithGen(callCtx, PoolStandard, t.TempDir(), nil)
			errCh <- err
		}()
		select {
		case <-started:
		case <-time.After(3 * time.Second):
			t.Fatal("timed out waiting for session/new")
		}
		cancel()
		select {
		case <-errCh:
		case <-time.After(3 * time.Second):
			t.Fatal("timed out waiting for canceled session/new return")
		}

		close(gate)
		select {
		case <-settled:
		case <-time.After(3 * time.Second):
			t.Fatal("timed out waiting for late session/new settle")
		}
		if !mgr.IsDiscoveryPermanentlyQuarantined(PoolStandard) {
			t.Fatal("expected permanent discovery quarantine on late malformed [] session/new result")
		}
	})

	t.Run("late_empty_object_quarantines", func(t *testing.T) {
		gate := make(chan struct{})
		started := make(chan struct{}, 1)
		settled := make(chan string, 2)
		mgr := NewPoolManager(ManagerOptions{
			ProcessFactory: newCustomFactory(gate, started, map[string]any{"result": map[string]any{}}),
			OnCreatesSettled: func(pool string) {
				settled <- pool
			},
		})
		defer mgr.Close()

		callCtx, cancel := context.WithCancel(context.Background())
		errCh := make(chan error, 1)
		go func() {
			_, _, err := mgr.NewSessionInPoolWithGen(callCtx, PoolStandard, t.TempDir(), nil)
			errCh <- err
		}()
		select {
		case <-started:
		case <-time.After(3 * time.Second):
			t.Fatal("timed out waiting for session/new")
		}
		cancel()
		<-errCh

		close(gate)
		select {
		case <-settled:
		case <-time.After(3 * time.Second):
			t.Fatal("timed out waiting for late empty-object settle")
		}
		if !mgr.IsDiscoveryPermanentlyQuarantined(PoolStandard) {
			t.Fatal("expected permanent discovery quarantine on late {} empty-ID session/new result")
		}
	})

	t.Run("late_rpc_error_does_not_permanently_quarantine", func(t *testing.T) {
		gate := make(chan struct{})
		started := make(chan struct{}, 1)
		settled := make(chan string, 2)
		mgr := NewPoolManager(ManagerOptions{
			ProcessFactory: newCustomFactory(gate, started, map[string]any{
				"error": &RPCError{Code: -32603, Message: "rejected"},
			}),
			OnCreatesSettled: func(pool string) {
				settled <- pool
			},
		})
		defer mgr.Close()

		callCtx, cancel := context.WithCancel(context.Background())
		errCh := make(chan error, 1)
		go func() {
			_, _, err := mgr.NewSessionInPoolWithGen(callCtx, PoolStandard, t.TempDir(), nil)
			errCh <- err
		}()
		select {
		case <-started:
		case <-time.After(3 * time.Second):
			t.Fatal("timed out waiting for session/new")
		}
		cancel()
		<-errCh

		close(gate)
		select {
		case <-settled:
		case <-time.After(3 * time.Second):
			t.Fatal("timed out waiting for late RPC error settle")
		}
		if mgr.IsDiscoveryQuarantined(PoolStandard) {
			t.Fatal("clean late JSON-RPC error should not leave pool quarantined")
		}
	})
}
