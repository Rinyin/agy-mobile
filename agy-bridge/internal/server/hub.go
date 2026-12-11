package server

import (
	"context"
	"encoding/json"
	"log/slog"
	"net/http"
	"strconv"
	"sync"
	"time"

	"github.com/coder/websocket"

	"agy-bridge/internal/store"
)

const (
	wsWriteTimeout    = 10 * time.Second
	wsPingInterval    = 25 * time.Second
	wsPingTimeout     = 10 * time.Second
	wsClientBuf       = 1024
	wsMaxReplayEvents = 2000

	// WSCloseTokenRotated notifies WebSocket peers that the bridge bearer token rotated.
	WSCloseTokenRotated websocket.StatusCode = 4401
)

// SnapshotProvider supplies initial sync.snapshot data for newly connected WebSocket clients.
type SnapshotProvider func(ctx context.Context) (SyncSnapshotPayload, error)

// SyncSnapshotPayload matches Section 4.3 `sync.snapshot` payload.
type SyncSnapshotPayload struct {
	DBEpoch            string                `json:"db_epoch,omitempty"`
	LatestSeq          int64                 `json:"latest_seq"`
	ActiveTaskCount    int                   `json:"active_task_count"`
	PendingPermissions []any                 `json:"pending_permissions"`
	SessionsSummary    []store.Session       `json:"sessions_summary"`
	QueuedPrompts      []QueuedPromptSummary `json:"queued_prompts,omitempty"`
}

type wsOutboundMsg struct {
	seq  int64
	data []byte
}

// Hub manages active WebSocket subscribers and broadcasts monotonic events.
type Hub struct {
	store            *store.Store
	snapshotProvider SnapshotProvider
	logger           *slog.Logger

	mu         sync.RWMutex
	clients    map[*wsClient]struct{}
	minAuthGen uint64 // Registration and revocation share the same lock.
}

type authTokenGenContextKey struct{}

func withAuthTokenGen(ctx context.Context, gen uint64) context.Context {
	return context.WithValue(ctx, authTokenGenContextKey{}, gen)
}

func authTokenGenFromContext(ctx context.Context) uint64 {
	if ctx == nil {
		return 0
	}
	if gen, ok := ctx.Value(authTokenGenContextKey{}).(uint64); ok {
		return gen
	}
	return 0
}

type wsClient struct {
	conn      *websocket.Conn
	send      chan wsOutboundMsg
	done      chan struct{}
	authGen   uint64
	closeOnce sync.Once
	doneOnce  sync.Once
}

func (c *wsClient) closeSlow() {
	c.closeOnce.Do(func() {
		go func() {
			_ = c.conn.Close(websocket.StatusTryAgainLater, "slow consumer")
		}()
	})
}

// NewHub creates a WebSocket event broadcast hub backed by SQLite store for after_seq replay.
func NewHub(st *store.Store, snapshotProvider SnapshotProvider, logger *slog.Logger) *Hub {
	if logger == nil {
		logger = slog.Default()
	}
	return &Hub{
		store:            st,
		snapshotProvider: snapshotProvider,
		logger:           logger,
		clients:          make(map[*wsClient]struct{}),
	}
}

// Broadcast serializes an event envelope and delivers it to all connected WebSocket clients.
func (h *Hub) Broadcast(ev store.Event) {
	data, err := json.Marshal(ev)
	if err != nil {
		h.logger.Error("ws hub marshal event failed", "seq", ev.Seq, "type", ev.Type, "err", err)
		return
	}

	msg := wsOutboundMsg{seq: ev.Seq, data: data}
	h.mu.RLock()
	defer h.mu.RUnlock()
	for cl := range h.clients {
		select {
		case cl.send <- msg:
		default:
			// Slow consumer: drop connection so it reconnects cleanly with after_seq.
			cl.closeSlow()
		}
	}
}

// ClientCount returns the number of currently connected WebSocket subscribers.
func (h *Hub) ClientCount() int {
	if h == nil {
		return 0
	}
	h.mu.RLock()
	n := len(h.clients)
	h.mu.RUnlock()
	return n
}

// CloseAll closes all active WebSocket client connections (used during graceful server shutdown).
func (h *Hub) CloseAll() {
	h.CloseAllWithStatus(websocket.StatusGoingAway, "server shutting down")
}

// CloseAllWithStatus disconnects every active WebSocket subscriber using the specified RFC 6455 close code and reason.
func (h *Hub) CloseAllWithStatus(code websocket.StatusCode, reason string) {
	h.mu.Lock()
	clients := make([]*wsClient, 0, len(h.clients))
	for cl := range h.clients {
		clients = append(clients, cl)
		delete(h.clients, cl)
	}
	h.mu.Unlock()

	for _, cl := range clients {
		c := cl
		c.closeOnce.Do(func() {
			_ = c.conn.Close(code, reason)
		})
	}
}

// CloseBeforeGenWithStatus disconnects active WebSocket subscribers authenticated under a token
// generation strictly older than minGen without disrupting clients already connected with a newer token.
func (h *Hub) CloseBeforeGenWithStatus(minGen uint64, code websocket.StatusCode, reason string) {
	if minGen == 0 {
		return
	}
	h.mu.Lock()
	h.minAuthGen = max(h.minAuthGen, minGen)
	var stale []*wsClient
	for cl := range h.clients {
		if cl.authGen < h.minAuthGen {
			stale = append(stale, cl)
			delete(h.clients, cl)
		}
	}
	h.mu.Unlock()

	for _, cl := range stale {
		c := cl
		c.closeOnce.Do(func() {
			_ = c.conn.Close(code, reason)
		})
	}
}

// ServeWS upgrades an authenticated HTTP request to WebSocket, sends sync.snapshot,
// replays missed events with seq > after_seq, and streams live broadcasts.
func (h *Hub) ServeWS(w http.ResponseWriter, r *http.Request) {
	var afterSeq int64
	if raw := r.URL.Query().Get("after_seq"); raw != "" {
		parsed, err := strconv.ParseInt(raw, 10, 64)
		if err != nil || parsed < 0 {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid after_seq query parameter")
			return
		}
		afterSeq = parsed
	}

	conn, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		InsecureSkipVerify: true, // Authenticated via Bearer token over private mesh
	})
	if err != nil {
		h.logger.Warn("ws accept failed", "err", err)
		return
	}
	defer conn.CloseNow()

	ctx, cancel := context.WithCancel(r.Context())
	defer cancel()

	// Register client BEFORE reading snapshot/replay so no live events are lost in the gap.
	cl := &wsClient{
		conn:    conn,
		send:    make(chan wsOutboundMsg, wsClientBuf),
		done:    make(chan struct{}),
		authGen: authTokenGenFromContext(r.Context()),
	}
	if !h.addClient(cl) {
		return
	}
	defer h.removeClient(cl)

	// Start draining client control/text frames immediately so Ping/Close are handled during replay.
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		for {
			_, _, err := conn.Read(ctx)
			if err != nil {
				cancel()
				return
			}
		}
	}()

	// 1. Send sync.snapshot as the very first frame.
	var snap SyncSnapshotPayload
	if h.snapshotProvider != nil {
		snapCtx, snapCancel := context.WithTimeout(ctx, 10*time.Second)
		s, err := h.snapshotProvider(snapCtx)
		snapCancel()
		if err != nil {
			h.logger.Warn("ws snapshot provider failed", "err", err)
			_ = conn.Close(websocket.StatusInternalError, "snapshot failed")
			return
		}
		snap = s
	}
	snapPayload, _ := json.Marshal(snap)
	snapEnv := store.Event{
		// Keep envelope Seq=0 so clients never advance last_acked_seq before after_seq replay finishes
		// (the server's latest watermark is conveyed inside payload.latest_seq).
		Seq:       0,
		Ts:        time.Now().UTC().Format(time.RFC3339Nano),
		SessionID: "",
		Type:      "sync.snapshot",
		Payload:   snapPayload,
	}
	snapBytes, _ := json.Marshal(snapEnv)
	if err := writeWSMessage(ctx, conn, snapBytes); err != nil {
		return
	}

	// 2. Replay missed events with seq > afterSeq from SQLite.
	var lastSentSeq int64 = afterSeq
	if r.URL.Query().Has("after_seq") && h.store != nil {
		replayed := 0
		for {
			remaining := wsMaxReplayEvents - replayed
			batchSize := 500
			if remaining <= 500 {
				batchSize = remaining + 1
			}
			repCtx, repCancel := context.WithTimeout(ctx, 10*time.Second)
			events, err := h.store.ListEventsAfter(repCtx, lastSentSeq, batchSize)
			repCancel()
			if err != nil {
				h.logger.Warn("ws after_seq replay failed", "after_seq", lastSentSeq, "err", err)
				_ = conn.Close(websocket.StatusInternalError, "replay failed")
				return
			}
			if len(events) == 0 {
				break
			}
			truncated := len(events) > remaining
			if truncated {
				events = events[:remaining]
			}
			for _, ev := range events {
				raw, err := json.Marshal(ev)
				if err != nil {
					continue
				}
				if err := writeWSMessage(ctx, conn, raw); err != nil {
					return
				}
				replayed++
				if ev.Seq > lastSentSeq {
					lastSentSeq = ev.Seq
				}
			}
			if truncated {
				payload, _ := json.Marshal(map[string]any{
					"db_epoch":            snap.DBEpoch,
					"requested_after_seq": afterSeq,
					"replayed_count":      replayed,
					"last_replayed_seq":   lastSentSeq,
					"latest_seq":          snap.LatestSeq,
					"reason":              "replay_limit_exceeded",
				})
				raw, _ := json.Marshal(store.Event{
					Seq:       0,
					Ts:        time.Now().UTC().Format(time.RFC3339Nano),
					SessionID: "",
					Type:      "sync.truncated",
					Payload:   payload,
				})
				if err := writeWSMessage(ctx, conn, raw); err != nil {
					return
				}
				lastSentSeq = max(lastSentSeq, snap.LatestSeq)
				break
			}
			if len(events) < batchSize {
				break
			}
		}
	} else if snap.LatestSeq > lastSentSeq {
		// If client did not specify after_seq, start live streaming after current snapshot seq.
		lastSentSeq = snap.LatestSeq
	}

	// 3. Writer loop handles deduplicated live broadcasts + periodic Ping/Pong heartbeat.
	pingTicker := time.NewTicker(wsPingInterval)
	defer pingTicker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-readDone:
			return
		case msg := <-cl.send:
			// Deduplicate events already sent during after_seq replay without re-unmarshaling JSON.
			if msg.seq > 0 && msg.seq <= lastSentSeq {
				continue
			}
			if err := writeWSMessage(ctx, conn, msg.data); err != nil {
				return
			}
			if msg.seq > lastSentSeq {
				lastSentSeq = msg.seq
			}
		case <-pingTicker.C:
			pingCtx, pingCancel := context.WithTimeout(ctx, wsPingTimeout)
			err := conn.Ping(pingCtx)
			pingCancel()
			if err != nil {
				h.logger.Debug("ws ping failed, closing connection", "err", err)
				return
			}
		}
	}
}

func (h *Hub) addClient(cl *wsClient) bool {
	h.mu.Lock()
	if cl.authGen < h.minAuthGen {
		h.mu.Unlock()
		cl.closeOnce.Do(func() {
			_ = cl.conn.Close(WSCloseTokenRotated, "token rotated")
		})
		return false
	}
	h.clients[cl] = struct{}{}
	h.mu.Unlock()
	return true
}

func (h *Hub) removeClient(cl *wsClient) {
	h.mu.Lock()
	delete(h.clients, cl)
	h.mu.Unlock()
	cl.doneOnce.Do(func() { close(cl.done) })
}

func writeWSMessage(parent context.Context, conn *websocket.Conn, payload []byte) error {
	ctx, cancel := context.WithTimeout(parent, wsWriteTimeout)
	defer cancel()
	return conn.Write(ctx, websocket.MessageText, payload)
}
