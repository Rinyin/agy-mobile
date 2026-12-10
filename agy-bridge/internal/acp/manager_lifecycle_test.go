package acp

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type lifecycleRequest struct {
	ID     json.RawMessage `json:"id"`
	Method string          `json:"method"`
	Params json.RawMessage `json:"params"`
}

type lifecyclePeer struct {
	client      *RPCClient
	opts        RPCOptions
	initStarted chan struct{}
	initOnce    sync.Once
	initGate    <-chan struct{}
	initErr     *RPCError
	newGate     <-chan struct{}
	newStarted  chan string
	sequence    atomic.Int64
	writeMu     sync.Mutex
	output      *io.PipeWriter
	mu          sync.Mutex
	requests    []lifecycleRequest
	ordinal     int
}

func (p *lifecyclePeer) send(value any) {
	p.writeMu.Lock()
	defer p.writeMu.Unlock()
	_ = json.NewEncoder(p.output).Encode(value)
}

func (p *lifecyclePeer) respond(req lifecycleRequest) {
	result := map[string]any{}
	switch req.Method {
	case "initialize":
		p.initOnce.Do(func() { close(p.initStarted) })
		if p.initGate != nil {
			<-p.initGate
		}
		if p.initErr != nil {
			p.send(map[string]any{"jsonrpc": "2.0", "id": req.ID, "error": p.initErr})
			return
		}
		result["protocolVersion"] = 1
	case "session/new":
		sid := fmt.Sprintf("lifecycle-%d-%d", p.ordinal, p.sequence.Add(1))
		select {
		case p.newStarted <- sid:
		default:
		}
		if p.newGate != nil {
			<-p.newGate
		}
		result["sessionId"] = sid
	case "session/list":
		result["sessions"] = []any{}
	case "session/load", "session/resume":
		var params map[string]string
		_ = json.Unmarshal(req.Params, &params)
		result["sessionId"] = params["sessionId"]
	}
	p.send(map[string]any{"jsonrpc": "2.0", "id": req.ID, "result": result})
}

type lifecycleHarness struct {
	mu       sync.Mutex
	peers    []*lifecyclePeer
	initGate <-chan struct{}
	initErr  *RPCError
	newGate  <-chan struct{}
}

func (h *lifecycleHarness) factory(pool string, opts RPCOptions) (*RPCClient, error) {
	input, bridgeInput := io.Pipe()
	bridgeOutput, output := io.Pipe()
	h.mu.Lock()
	p := &lifecyclePeer{opts: opts, initStarted: make(chan struct{}), initGate: h.initGate, initErr: h.initErr, newGate: h.newGate, newStarted: make(chan string, 4), output: output, ordinal: len(h.peers) + 1}
	h.peers = append(h.peers, p)
	h.mu.Unlock()
	p.client = NewPipeRPC(bridgeInput, bridgeOutput, nil, opts)
	go func() {
		defer input.Close()
		defer output.Close()
		decoder := json.NewDecoder(input)
		for {
			var req lifecycleRequest
			if decoder.Decode(&req) != nil {
				return
			}
			p.mu.Lock()
			p.requests = append(p.requests, req)
			p.mu.Unlock()
			go p.respond(req)
		}
	}()
	return p.client, nil
}

func (h *lifecycleHarness) peer(t *testing.T, index int) *lifecyclePeer {
	t.Helper()
	deadline := time.NewTimer(2 * time.Second)
	defer deadline.Stop()
	ticker := time.NewTicker(time.Millisecond)
	defer ticker.Stop()
	for {
		h.mu.Lock()
		if len(h.peers) > index {
			p := h.peers[index]
			h.mu.Unlock()
			return p
		}
		h.mu.Unlock()
		select {
		case <-deadline.C:
			t.Fatal("peer was not spawned")
		case <-ticker.C:
		}
	}
}

func lifecycleReceive[T any](t *testing.T, ch <-chan T) T {
	t.Helper()
	select {
	case value := <-ch:
		return value
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for lifecycle transition")
		var zero T
		return zero
	}
}

func lifecycleRelease(ch chan struct{}) func() {
	var once sync.Once
	return func() { once.Do(func() { close(ch) }) }
}

func TestLifecycleSingleflightCallerCancellation(t *testing.T) {
	gate := make(chan struct{})
	release := lifecycleRelease(gate)
	defer release()
	h := &lifecycleHarness{initGate: gate}
	m := NewPoolManager(ManagerOptions{ProcessFactory: h.factory})
	defer m.Close()
	ctx, cancel := context.WithCancel(context.Background())
	first := make(chan error, 1)
	go func() { _, err := m.Start(ctx); first <- err }()
	p := h.peer(t, 0)
	lifecycleReceive(t, p.initStarted)
	second := make(chan error, 1)
	go func() { _, err := m.Start(context.Background()); second <- err }()
	cancel()
	if err := lifecycleReceive(t, first); !errors.Is(err, context.Canceled) {
		t.Fatalf("first waiter: %v", err)
	}
	if m.IsPoolReady(PoolStandard) {
		t.Fatal("blocked initialization was published")
	}
	release()
	if err := lifecycleReceive(t, second); err != nil {
		t.Fatal(err)
	}
	h.mu.Lock()
	count := len(h.peers)
	h.mu.Unlock()
	if count != 1 || !m.IsPoolReady(PoolStandard) {
		t.Fatalf("shared initialization count=%d ready=%v", count, m.IsPoolReady(PoolStandard))
	}
}

func TestLifecycleCloseReloadAndDeadPublication(t *testing.T) {
	for _, mode := range []string{"close", "reload", "exit_before_publication"} {
		t.Run(mode, func(t *testing.T) {
			gate := make(chan struct{})
			release := lifecycleRelease(gate)
			defer release()
			h := &lifecycleHarness{initGate: gate}
			m := NewPoolManager(ManagerOptions{ProcessFactory: h.factory})
			defer m.Close()
			result := make(chan error, 1)
			go func() { _, err := m.Start(context.Background()); result <- err }()
			p := h.peer(t, 0)
			lifecycleReceive(t, p.initStarted)
			if mode == "exit_before_publication" {
				m.standard.mu.Lock()
				release()
				_ = p.client.Close()
				m.standard.mu.Unlock()
			} else if mode == "reload" {
				if err := m.ReloadWithProxy(nil); err != nil {
					t.Fatal(err)
				}
			} else {
				if err := m.Close(); err != nil {
					t.Fatal(err)
				}
			}
			if err := lifecycleReceive(t, result); err == nil {
				t.Fatal("obsolete initialization succeeded")
			}
			if m.IsPoolReady(PoolStandard) {
				t.Fatal("obsolete/dead client published")
			}
			release()
			if mode == "reload" {
				h.mu.Lock()
				h.initGate = nil
				h.mu.Unlock()
				if _, err := m.Start(context.Background()); err != nil {
					t.Fatal(err)
				}
				client, gen := m.PoolClient(PoolStandard)
				if client == p.client || gen <= 1 {
					t.Fatal("reload did not publish a fresh generation")
				}
			}
		})
	}
}

func TestLifecycleOldMessagesAndForgetIdentity(t *testing.T) {
	h := &lifecycleHarness{}
	var permissions atomic.Int64
	m := NewPoolManager(ManagerOptions{ProcessFactory: h.factory, OnPermission: func(context.Context, string, json.RawMessage, json.RawMessage) (any, *RPCError) {
		permissions.Add(1)
		return nil, nil
	}})
	defer m.Close()
	meta, oldGen, err := m.NewSessionInPoolWithGen(context.Background(), PoolStandard, t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	old := h.peer(t, 0)
	if err := m.ReloadWithProxy(nil); err != nil {
		t.Fatal(err)
	}
	if _, err := m.ActivateSession(context.Background(), meta.SessionID, t.TempDir(), PoolStandard, true); err != nil {
		t.Fatal(err)
	}
	current, gen := m.PoolClient(PoolStandard)
	params, _ := json.Marshal(map[string]any{"sessionId": meta.SessionID, "update": map[string]any{"sessionUpdate": "available_commands_update", "availableCommands": []map[string]string{{"name": "obsolete"}}}})
	old.opts.OnNotify("session/update", params)
	permissionParams, _ := json.Marshal(map[string]string{"sessionId": meta.SessionID})
	_, rpcErr := old.opts.OnRequest(context.Background(), json.RawMessage("1"), "session/request_permission", permissionParams)
	if rpcErr != nil || permissions.Load() != 0 {
		t.Fatalf("obsolete permission reached callback: %v", rpcErr)
	}
	if len(m.CachedAvailableCommands(meta.SessionID)) != 0 {
		t.Fatal("old client rewrote commands")
	}
	m.ForgetSession(meta.SessionID, old.client, oldGen)
	if !m.IsSessionLive(meta.SessionID, PoolStandard, gen) {
		t.Fatal("stale ForgetSession erased replacement ownership")
	}
	m.ForgetSession(meta.SessionID, current, gen)
	if m.CachedSessionMeta(meta.SessionID) != nil {
		t.Fatal("matching ForgetSession left metadata")
	}
	newPeer := h.peer(t, 1)
	newPeer.opts.OnNotify("session/update", params)
	if len(m.CachedAvailableCommands(meta.SessionID)) != 0 {
		t.Fatal("forgotten SID was repopulated")
	}
}

func TestLifecycleCloseUsesExplicitOriginalClient(t *testing.T) {
	h := &lifecycleHarness{}
	m := NewPoolManager(ManagerOptions{ProcessFactory: h.factory})
	defer m.Close()
	meta, _, err := m.NewSessionInPoolWithGen(context.Background(), PoolStandard, t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	old := h.peer(t, 0)
	other, err := h.factory(PoolStandard, RPCOptions{Label: PoolStandard})
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	m.standard.mu.Lock()
	m.standard.client = other
	m.standard.generation++
	m.standard.mu.Unlock()
	if err := m.CloseSessionOnClient(context.Background(), old.client, meta.SessionID); err != nil {
		t.Fatal(err)
	}
	old.mu.Lock()
	closes := 0
	for _, req := range old.requests {
		if req.Method == "session/close" {
			closes++
		}
	}
	old.mu.Unlock()
	newPeer := h.peer(t, 1)
	newPeer.mu.Lock()
	newCloses := 0
	for _, req := range newPeer.requests {
		if req.Method == "session/close" {
			newCloses++
		}
	}
	newPeer.mu.Unlock()
	if closes != 1 || newCloses != 0 {
		t.Fatalf("close routing: old=%d new=%d", closes, newCloses)
	}
}

func TestLifecycleStatusSnapshotsStayOrdered(t *testing.T) {
	entered, gate := make(chan struct{}), make(chan struct{})
	release := lifecycleRelease(gate)
	defer release()
	statuses := make(chan managerStatus, 2)
	m := NewPoolManager(ManagerOptions{OnServerStatusSeq: func(ready bool, auth string, seq uint64) {
		if seq == 1 {
			close(entered)
			<-gate
		}
		statuses <- managerStatus{ready, auth, seq}
	}})
	defer m.Close()
	finished := make(chan struct{})
	go func() { m.updateStatus(true, AuthStatusUnauthenticated); close(finished) }()
	lifecycleReceive(t, entered)
	m.updateStatus(true, AuthStatusAuthenticated)
	auth, seq := m.AuthStatusWithSeq()
	if auth != AuthStatusAuthenticated || seq != 2 {
		t.Fatalf("current snapshot: %s %d", auth, seq)
	}
	release()
	lifecycleReceive(t, finished)
	first, second := lifecycleReceive(t, statuses), lifecycleReceive(t, statuses)
	if first.seq != 1 || first.auth != AuthStatusUnauthenticated || second.seq != 2 || second.auth != AuthStatusAuthenticated {
		t.Fatalf("mutable/out-of-order snapshots: %+v %+v", first, second)
	}
}

func TestLifecycleRPCBufferedResponseAtomicHandoff(t *testing.T) {
	late := make(chan rpcResponse, 1)
	entry := &pendingCall{ch: make(chan rpcResponse, 1), late: func(resp rpcResponse) { late <- resp }}
	entry.possibleSent.Store(true)
	key := canonicalIDKey(json.RawMessage("1"))
	c := &RPCClient{
		logger:  slog.New(slog.NewTextHandler(io.Discard, nil)),
		pending: map[string]*pendingCall{key: entry},
	}
	c.handleLine([]byte(`{"jsonrpc":"2.0","id":1,"result":{"sessionId":"buffered"}}`))
	if !c.abandonPending(key, entry, context.Canceled) {
		t.Fatal("buffered response was not handed off")
	}
	resp := lifecycleReceive(t, late)
	var result map[string]string
	if err := json.Unmarshal(resp.Result, &result); err != nil {
		t.Fatal(err)
	}
	if result["sessionId"] != "buffered" || !resp.Sent || len(c.pending) != 0 {
		t.Fatalf("lost buffered result: %+v", resp)
	}
}

func TestLifecycleInitializeWrapsAuthRequiredError(t *testing.T) {
	h := &lifecycleHarness{
		initErr: &RPCError{Code: CodeAuthRequired, Message: "login required"},
	}
	m := NewPoolManager(ManagerOptions{ProcessFactory: h.factory})
	defer m.Close()
	_, err := m.Start(context.Background())
	if !errors.Is(err, ErrAuthRequired) {
		t.Fatalf("expected ErrAuthRequired wrapper from initialize, got %v", err)
	}
	if auth, _ := m.AuthStatusWithSeq(); auth != AuthStatusUnauthenticated {
		t.Fatalf("expected unauthenticated status after initialize auth failure, got %q", auth)
	}
}

func TestLifecycleRPCWrittenFrameCancellation(t *testing.T) {
	newGate, writeGate := make(chan struct{}), make(chan struct{})
	releaseNew, releaseWrite := lifecycleRelease(newGate), lifecycleRelease(writeGate)
	defer releaseNew()
	defer releaseWrite()
	h := &lifecycleHarness{newGate: newGate}
	cl, err := h.factory(PoolStandard, RPCOptions{Label: PoolStandard})
	if err != nil {
		t.Fatal(err)
	}
	defer cl.Close()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	cl.afterWriteComplete = func() { cancel(); <-writeGate }
	late := make(chan rpcResponse, 1)
	type outcome struct {
		detached bool
		err      error
	}
	returned := make(chan outcome, 1)
	go func() {
		detached, err := cl.CallWithLateHandler(ctx, "session/new", map[string]any{"cwd": "/synthetic"}, nil, func(resp rpcResponse) { late <- resp })
		returned <- outcome{detached, err}
	}()
	p := h.peer(t, 0)
	sid := lifecycleReceive(t, p.newStarted)
	result := lifecycleReceive(t, returned)
	if !result.detached || !errors.Is(result.err, context.Canceled) {
		t.Fatalf("written-frame cancellation: %+v", result)
	}
	releaseWrite()
	releaseNew()
	resp := lifecycleReceive(t, late)
	var raw map[string]string
	_ = json.Unmarshal(resp.Result, &raw)
	if !resp.Sent || raw["sessionId"] != sid {
		t.Fatalf("written frame was treated as unsent: %+v", resp)
	}
}
