package server

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/store"
)

func dialLifecyclePeer(t *testing.T, ctx context.Context, url, token, query string) *websocket.Conn {
	t.Helper()
	wsURL := "ws" + strings.TrimPrefix(url, "http") + "/api/v1/ws" + query
	conn, _, err := websocket.Dial(ctx, wsURL, &websocket.DialOptions{
		HTTPHeader: http.Header{"Authorization": []string{"Bearer " + token}},
	})
	if err != nil {
		t.Fatalf("dial WebSocket peer: %v", err)
	}
	t.Cleanup(func() { _ = conn.CloseNow() })
	return conn
}

func readLifecyclePeerEvent(t *testing.T, ctx context.Context, conn *websocket.Conn) store.Event {
	t.Helper()
	_, frame, err := conn.Read(ctx)
	if err != nil {
		t.Fatalf("read WebSocket event: %v", err)
	}
	var ev store.Event
	if err := json.Unmarshal(frame, &ev); err != nil {
		t.Fatalf("decode WebSocket event: %v", err)
	}
	return ev
}

func readLifecyclePeerSnapshot(t *testing.T, ctx context.Context, conn *websocket.Conn) SyncSnapshotPayload {
	t.Helper()
	ev := readLifecyclePeerEvent(t, ctx, conn)
	if ev.Type != "sync.snapshot" || ev.Seq != 0 {
		t.Fatalf("expected initial seq-zero sync.snapshot, got %+v", ev)
	}
	var snapshot SyncSnapshotPayload
	if err := json.Unmarshal(ev.Payload, &snapshot); err != nil {
		t.Fatalf("decode WebSocket snapshot: %v", err)
	}
	return snapshot
}

func waitForLifecyclePeerEvent(t *testing.T, ctx context.Context, conn *websocket.Conn, typ, sessionID string) store.Event {
	t.Helper()
	for {
		ev := readLifecyclePeerEvent(t, ctx, conn)
		if ev.Type == typ && ev.SessionID == sessionID {
			if ev.Seq <= 0 {
				t.Fatalf("%s must have a replay cursor, got %d", typ, ev.Seq)
			}
			return ev
		}
	}
}

func TestSessionLifecycleReachesConnectedAndReconnectedPeer(t *testing.T) {
	ts, _, token, _ := setupStage2TestServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	peer := dialLifecyclePeer(t, ctx, ts.URL, token, "")
	readLifecyclePeerSnapshot(t, ctx, peer)

	id := createLifecycleTestSession(t, ts.URL, token)
	created := waitForLifecyclePeerEvent(t, ctx, peer, "session.created", id)
	var payload struct {
		Session store.Session `json:"session"`
	}
	if err := json.Unmarshal(created.Payload, &payload); err != nil || payload.Session.SessionID != id || payload.Session.ProjectID != "demo" {
		t.Fatalf("created event did not carry the new session: %s (%v)", created.Payload, err)
	}

	res := doReq(t, "DELETE", ts.URL+"/api/v1/sessions/"+id, token, nil, "")
	res.Body.Close()
	if res.StatusCode != http.StatusOK {
		t.Fatalf("delete session returned %d", res.StatusCode)
	}
	deleted := waitForLifecyclePeerEvent(t, ctx, peer, "session.deleted", id)
	if deleted.Seq <= created.Seq {
		t.Fatalf("delete cursor %d is not after creation cursor %d", deleted.Seq, created.Seq)
	}
	_ = peer.CloseNow()

	// Reconnect a peer whose last saved cursor predates the deletion.
	peer = dialLifecyclePeer(t, ctx, ts.URL, token, fmt.Sprintf("?after_seq=%d", created.Seq))
	snapshot := readLifecyclePeerSnapshot(t, ctx, peer)
	for _, sess := range snapshot.SessionsSummary {
		if sess.SessionID == id {
			t.Fatalf("snapshot resurrected deleted session %s", id)
		}
	}
	replayed := waitForLifecyclePeerEvent(t, ctx, peer, "session.deleted", id)
	if replayed.Seq != deleted.Seq {
		t.Fatalf("replayed deletion seq %d, want original seq %d", replayed.Seq, deleted.Seq)
	}
}

func TestConcurrentEmitsReachPeerExactlyOnceInSequenceOrder(t *testing.T) {
	ts, srv, token, _ := setupStage2TestServer(t)
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	peer := dialLifecyclePeer(t, ctx, ts.URL, token, "")
	snapshot := readLifecyclePeerSnapshot(t, ctx, peer)
	const eventType = "test.concurrent_event"
	const sentinelType = "test.concurrent_end"
	const count = 160
	start := make(chan struct{})
	var emitters sync.WaitGroup
	for id := range count {
		emitters.Add(1)
		go func() {
			defer emitters.Done()
			<-start
			srv.emitEvent("", eventType, map[string]int{"id": id})
		}()
	}
	func() {
		// Stall live delivery after persistence so simultaneous writes exercise the handoff
		// between the database and the peer instead of usually completing on one goroutine.
		srv.hub.mu.Lock()
		defer srv.hub.mu.Unlock()
		close(start)
		ticker := time.NewTicker(time.Millisecond)
		defer ticker.Stop()
		for {
			persisted, err := srv.store.ListEventsAfter(ctx, snapshot.LatestSeq, 1)
			if err != nil {
				t.Fatal(err)
			}
			if len(persisted) > 0 {
				return
			}
			select {
			case <-ticker.C:
			case <-ctx.Done():
				t.Fatal("no concurrent event reached persistence")
			}
		}
	}()
	// The full batch fits in the hub's peer buffer, so every writer can finish before reading.
	emitters.Wait()
	srv.emitEvent("", sentinelType, nil)

	seen := make(map[int]bool, count)
	last := snapshot.LatestSeq
	for {
		ev := readLifecyclePeerEvent(t, ctx, peer)
		if ev.Seq > 0 {
			if ev.Seq <= last {
				t.Fatalf("positive WebSocket sequence went from %d to %d", last, ev.Seq)
			}
			last = ev.Seq
		}
		if ev.Type == sentinelType {
			break
		}
		if ev.Type != eventType {
			continue
		}
		var payload struct {
			ID *int `json:"id"`
		}
		if err := json.Unmarshal(ev.Payload, &payload); err != nil || payload.ID == nil || *payload.ID < 0 || *payload.ID >= count || seen[*payload.ID] {
			t.Fatalf("unexpected or repeated event payload %s (%v)", ev.Payload, err)
		}
		seen[*payload.ID] = true
	}
	if len(seen) != count {
		t.Fatalf("peer received %d of %d concurrent events before the sentinel", len(seen), count)
	}
}
