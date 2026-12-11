package acp

import (
	"bufio"
	"context"
	"errors"
	"strings"
	"testing"
	"time"
)

func TestReadBoundedLineLimits(t *testing.T) {
	r := bufio.NewReaderSize(strings.NewReader(strings.Repeat("a", 64)+"\n"), 16)
	if _, truncated, err := readBoundedLine(r, 32, false); !truncated || !errors.Is(err, ErrFrameTooLarge) {
		t.Fatalf("expected ErrFrameTooLarge when drainOverflow=false, truncated=%v err=%v", truncated, err)
	}

	r2 := bufio.NewReaderSize(strings.NewReader(strings.Repeat("b", 64)+"\nnext\n"), 16)
	line, truncated, err := readBoundedLine(r2, 16, true)
	if err != nil || !truncated || string(line) != strings.Repeat("b", 16) {
		t.Fatalf("expected truncated 16-byte line, got line=%q truncated=%v err=%v", string(line), truncated, err)
	}
	next, truncated2, err2 := readBoundedLine(r2, 16, true)
	if err2 != nil || truncated2 || string(next) != "next\n" {
		t.Fatalf("expected following line 'next\\n', got line=%q truncated=%v err=%v", string(next), truncated2, err2)
	}
}

func TestActivateSessionClearsForgottenEntry(t *testing.T) {
	h := &lifecycleHarness{}
	notified := make(chan string, 4)
	mgr := NewPoolManager(ManagerOptions{
		ProcessFactory: h.factory,
		OnUpdate: func(pool string, upd *NormalizedUpdate) {
			if upd != nil && upd.SessionID != "" {
				notified <- upd.SessionID
			}
		},
	})
	defer mgr.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	meta, gen, err := mgr.NewSessionInPoolWithGen(ctx, PoolStandard, t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	cl, _ := mgr.PoolClient(PoolStandard)
	mgr.ForgetSession(meta.SessionID, cl, gen)

	if _, err := mgr.ActivateSession(ctx, meta.SessionID, t.TempDir(), PoolStandard, true); err != nil {
		t.Fatal(err)
	}
	h.mu.Lock()
	peer := h.peers[0]
	h.mu.Unlock()
	peer.send(map[string]any{
		"jsonrpc": "2.0",
		"method":  "session/update",
		"params": map[string]any{
			"sessionId": meta.SessionID,
			"update": map[string]any{
				"sessionUpdate": "agent_message_chunk",
				"content":       map[string]any{"type": "text", "text": "resumed"},
			},
		},
	})

	select {
	case sid := <-notified:
		if sid != meta.SessionID {
			t.Fatalf("got notification for %q, want %q", sid, meta.SessionID)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for notification after reactivating forgotten session")
	}
}
