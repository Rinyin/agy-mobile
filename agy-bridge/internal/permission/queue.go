package permission

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Sentinel errors returned by Queue operations.
var (
	ErrPermissionNotFound = errors.New("permission request not found")
	ErrDuplicateRequest   = errors.New("permission request already exists")
	ErrInvalidOption      = errors.New("invalid permission option_id")
)

// Status represents the lifecycle state of a permission request.
type Status string

const (
	StatusPending   Status = "pending"
	StatusResolved  Status = "resolved"
	StatusCancelled Status = "cancelled"
)

// Decision is the final outcome delivered to the ACP waiter and returned to HTTP callers.
type Decision struct {
	ReqID      string    `json:"req_id"`
	SessionID  string    `json:"session_id"`
	RPCID      string    `json:"rpc_id"`
	Status     Status    `json:"status"`
	OptionID   string    `json:"decision_option_id"`
	ResolvedBy string    `json:"resolved_by"`
	ResolvedAt time.Time `json:"resolved_at"`
}

// Request represents a pending or resolved ACP permission approval request.
type Request struct {
	ReqID         string          `json:"req_id"`
	SessionID     string          `json:"session_id"`
	RPCID         string          `json:"rpc_id"`
	RiskLevel     RiskLevel       `json:"risk_level"`
	ToolName      string          `json:"tool_name"`
	Title         string          `json:"title"`
	Summary       string          `json:"summary"`
	CommandOrPath string          `json:"command_or_path"`
	DiffPreview   string          `json:"diff_preview,omitempty"`
	Options       []Option        `json:"options"`
	RawPayload    json.RawMessage `json:"raw_payload,omitempty"`
	Status        Status          `json:"status"`
	Decision      *Decision       `json:"decision,omitempty"`
	CreatedAt     time.Time       `json:"created_at"`
	ResolvedAt    *time.Time      `json:"resolved_at,omitempty"`
}

// Hooks allows callers (e.g., SQLite persistence or WebSocket broadcasters) to observe
// permission lifecycle transitions without coupling this package to storage.
// Hooks are always invoked outside Queue's internal mutex.
type Hooks interface {
	OnPermissionCreated(req *Request) error
	OnPermissionResolved(req *Request, decision Decision) error
}

// HookFuncs is a functional adapter implementing Hooks.
type HookFuncs struct {
	Created  func(req *Request) error
	Resolved func(req *Request, decision Decision) error
}

func (h HookFuncs) OnPermissionCreated(req *Request) error {
	if h.Created != nil {
		return h.Created(req)
	}
	return nil
}

func (h HookFuncs) OnPermissionResolved(req *Request, decision Decision) error {
	if h.Resolved != nil {
		return h.Resolved(req, decision)
	}
	return nil
}

type queueEntry struct {
	req          Request
	waiter       chan Decision
	created      chan struct{}
	createFailed atomic.Bool
}

// Queue manages pending ACP session/request_permission requests safely across goroutines.
// Requests NEVER auto-timeout; they stay pending indefinitely until resolved via Respond
// or cancelled via Cancel / CancelSession / CancelAll.
type Queue struct {
	mu      sync.RWMutex
	entries map[string]*queueEntry
	hooks   Hooks
	nowFn   func() time.Time
}

// NewQueue creates a new thread-safe permission queue with optional lifecycle hooks.
func NewQueue(hooks Hooks) *Queue {
	return &Queue{
		entries: make(map[string]*queueEntry),
		hooks:   hooks,
		nowFn:   func() time.Time { return time.Now().UTC() },
	}
}

// Register adds a new pending permission request and returns a snapshot plus a
// channel that delivers the Decision when Respond or Cancel* is called.
// The channel never times out on its own.
func (q *Queue) Register(req Request) (*Request, <-chan Decision, error) {
	if strings.TrimSpace(req.ReqID) == "" {
		req.ReqID = generateReqID()
	}
	if req.RiskLevel != RiskLow && req.RiskLevel != RiskHigh {
		// Fail-closed if caller forgot to set a valid RiskLevel.
		req.RiskLevel = RiskHigh
	}
	if req.CreatedAt.IsZero() {
		req.CreatedAt = q.nowFn()
	}
	req.Status = StatusPending
	req.Decision = nil
	req.ResolvedAt = nil
	req.Options = cloneOptions(req.Options)
	req.RawPayload = cloneBytes(req.RawPayload)

	entry := &queueEntry{
		req:     req,
		waiter:  make(chan Decision, 1),
		created: make(chan struct{}),
	}

	q.mu.Lock()
	if _, exists := q.entries[req.ReqID]; exists {
		q.mu.Unlock()
		return nil, nil, fmt.Errorf("%w: %s", ErrDuplicateRequest, req.ReqID)
	}
	hooks := q.hooks
	if hooks == nil {
		close(entry.created)
	}
	q.entries[req.ReqID] = entry
	snap := cloneRequest(&entry.req)
	q.mu.Unlock()

	if hooks != nil {
		err := hooks.OnPermissionCreated(snap)
		if err != nil {
			entry.createFailed.Store(true)
			q.mu.Lock()
			if cur, ok := q.entries[req.ReqID]; ok && cur == entry && cur.req.Status == StatusPending {
				delete(q.entries, req.ReqID)
			}
			q.mu.Unlock()
			close(entry.created)
			return nil, nil, err
		}
		close(entry.created)
	}

	return snap, entry.waiter, nil
}

// RegisterClassified is a convenience helper that classifies rawPayload against projectRoot
// and registers the resulting pending permission request in one step.
func (q *Queue) RegisterClassified(reqID, sessionID, rpcID string, rawPayload json.RawMessage, projectRoot string) (*Request, <-chan Decision, error) {
	c := ClassifyPayload(rawPayload, projectRoot)
	return q.Register(Request{
		ReqID:         reqID,
		SessionID:     sessionID,
		RPCID:         rpcID,
		RiskLevel:     c.RiskLevel,
		ToolName:      c.ToolName,
		Title:         c.Title,
		Summary:       c.Summary,
		CommandOrPath: c.CommandOrPath,
		DiffPreview:   c.DiffPreview,
		Options:       c.Options,
		RawPayload:    rawPayload,
	})
}

// Respond resolves a pending permission request idempotently.
//   - If reqID does not exist, returns ErrPermissionNotFound.
//   - If already resolved or cancelled, returns the existing Decision with alreadyResolved=true and nil error.
//   - If pending, validates optionID (non-empty, and matching one of the request's options when options exist),
//     transitions to StatusResolved, unblocks the waiter, invokes hooks.OnPermissionResolved once,
//     and returns (decision, false, hookErr).
func (q *Queue) Respond(reqID, optionID, source string) (Decision, bool, error) {
	optionID = strings.TrimSpace(optionID)
	source = strings.TrimSpace(source)
	if source == "" {
		source = "app"
	}

	q.mu.Lock()
	entry, ok := q.entries[reqID]
	if !ok {
		q.mu.Unlock()
		return Decision{}, false, fmt.Errorf("%w: %s", ErrPermissionNotFound, reqID)
	}

	if entry.req.Status != StatusPending {
		existing := *entry.req.Decision
		q.mu.Unlock()
		return existing, true, nil
	}

	if optionID == "" {
		q.mu.Unlock()
		return Decision{}, false, fmt.Errorf("%w: empty option_id", ErrInvalidOption)
	}
	if len(entry.req.Options) > 0 && !hasOption(entry.req.Options, optionID) {
		q.mu.Unlock()
		return Decision{}, false, fmt.Errorf("%w: %q not allowed for %s", ErrInvalidOption, optionID, reqID)
	}

	now := q.nowFn()
	dec := Decision{
		ReqID:      entry.req.ReqID,
		SessionID:  entry.req.SessionID,
		RPCID:      entry.req.RPCID,
		Status:     StatusResolved,
		OptionID:   optionID,
		ResolvedBy: source,
		ResolvedAt: now,
	}
	entry.req.Status = StatusResolved
	entry.req.Decision = &dec
	entry.req.ResolvedAt = &now
	entry.waiter <- dec
	close(entry.waiter)

	snap := cloneRequest(&entry.req)
	hooks := q.hooks
	created := entry.created
	q.mu.Unlock()

	var hookErr error
	if hooks != nil {
		<-created
		if !entry.createFailed.Load() {
			hookErr = hooks.OnPermissionResolved(snap, dec)
		}
	}
	return dec, false, hookErr
}

// Cancel cancels a single pending permission request and unblocks its waiter.
// If already resolved or cancelled, returns the existing decision with alreadyResolved=true.
func (q *Queue) Cancel(reqID, reason string) (Decision, bool, error) {
	reason = strings.TrimSpace(reason)
	if reason == "" {
		reason = "cancelled"
	}

	q.mu.Lock()
	entry, ok := q.entries[reqID]
	if !ok {
		q.mu.Unlock()
		return Decision{}, false, fmt.Errorf("%w: %s", ErrPermissionNotFound, reqID)
	}
	if entry.req.Status != StatusPending {
		existing := *entry.req.Decision
		q.mu.Unlock()
		return existing, true, nil
	}

	now := q.nowFn()
	dec := Decision{
		ReqID:      entry.req.ReqID,
		SessionID:  entry.req.SessionID,
		RPCID:      entry.req.RPCID,
		Status:     StatusCancelled,
		OptionID:   "",
		ResolvedBy: reason,
		ResolvedAt: now,
	}
	entry.req.Status = StatusCancelled
	entry.req.Decision = &dec
	entry.req.ResolvedAt = &now
	entry.waiter <- dec
	close(entry.waiter)

	snap := cloneRequest(&entry.req)
	hooks := q.hooks
	created := entry.created
	q.mu.Unlock()

	var hookErr error
	if hooks != nil {
		<-created
		if !entry.createFailed.Load() {
			hookErr = hooks.OnPermissionResolved(snap, dec)
		}
	}
	return dec, false, hookErr
}

// SelectAutoAllowOptionID picks the least-privileged official ACP allow option from opts
// (allow_once -> allow_always -> first allow-like option). Returns "" if opts is non-empty
// and contains no safe allow option.
func SelectAutoAllowOptionID(opts []Option) string {
	if len(opts) == 0 {
		return "allow_once"
	}
	isRejectLike := func(s string) bool {
		low := strings.ToLower(strings.TrimSpace(s))
		return strings.Contains(low, "reject") || strings.Contains(low, "deny") || strings.Contains(low, "cancel") || strings.Contains(low, "abort")
	}
	for _, o := range opts {
		if strings.EqualFold(strings.TrimSpace(o.Kind), "allow_once") || strings.EqualFold(strings.TrimSpace(o.OptionID), "allow_once") {
			if strings.TrimSpace(o.OptionID) != "" {
				return strings.TrimSpace(o.OptionID)
			}
		}
	}
	for _, o := range opts {
		if strings.EqualFold(strings.TrimSpace(o.Kind), "allow_always") || strings.EqualFold(strings.TrimSpace(o.OptionID), "allow_always") {
			if strings.TrimSpace(o.OptionID) != "" {
				return strings.TrimSpace(o.OptionID)
			}
		}
	}
	for _, o := range opts {
		id := strings.TrimSpace(o.OptionID)
		kind := strings.ToLower(strings.TrimSpace(o.Kind))
		idLow := strings.ToLower(id)
		if id == "" || isRejectLike(kind) || isRejectLike(idLow) {
			continue
		}
		if strings.HasPrefix(kind, "allow") || strings.Contains(kind, "allow") || strings.HasPrefix(idLow, "allow") || strings.Contains(idLow, "allow") {
			return id
		}
	}
	return ""
}

// AutoApproveMatching resolves every pending request satisfying match using the best
// official ACP allow option (allow_always -> allow_once -> first allow-kind option).
func (q *Queue) AutoApproveMatching(match func(*Request) bool, source string) []Decision {
	if strings.TrimSpace(source) == "" {
		source = "auto_approve_all"
	}
	pending := q.listPendingMatching(match)
	decisions := make([]Decision, 0, len(pending))
	for _, req := range pending {
		optID := SelectAutoAllowOptionID(req.Options)
		if optID == "" {
			continue
		}
		dec, alreadyResolved, err := q.Respond(req.ReqID, optID, source)
		if err == nil && !alreadyResolved {
			decisions = append(decisions, dec)
		}
	}
	return decisions
}

// CancelSession cancels all pending permission requests belonging to sessionID,
// unblocking every waiter with StatusCancelled, and returns the cancelled decisions.
func (q *Queue) CancelSession(sessionID string) []Decision {
	return q.cancelMatching(func(r *Request) bool {
		return r.SessionID == sessionID
	}, "session_cancelled")
}

// CancelAll cancels every pending permission request in the queue (e.g., on shutdown).
func (q *Queue) CancelAll(reason string) []Decision {
	if strings.TrimSpace(reason) == "" {
		reason = "shutdown"
	}
	return q.cancelMatching(func(*Request) bool { return true }, reason)
}

func (q *Queue) cancelMatching(match func(*Request) bool, reason string) []Decision {
	type cancelledItem struct {
		entry *queueEntry
		snap  *Request
		dec   Decision
	}

	q.mu.Lock()
	now := q.nowFn()
	var items []cancelledItem
	for _, entry := range q.entries {
		if entry.req.Status != StatusPending || !match(&entry.req) {
			continue
		}
		dec := Decision{
			ReqID:      entry.req.ReqID,
			SessionID:  entry.req.SessionID,
			RPCID:      entry.req.RPCID,
			Status:     StatusCancelled,
			OptionID:   "",
			ResolvedBy: reason,
			ResolvedAt: now,
		}
		entry.req.Status = StatusCancelled
		entry.req.Decision = &dec
		entry.req.ResolvedAt = &now
		entry.waiter <- dec
		close(entry.waiter)
		items = append(items, cancelledItem{
			entry: entry,
			snap:  cloneRequest(&entry.req),
			dec:   dec,
		})
	}
	hooks := q.hooks
	q.mu.Unlock()

	sort.Slice(items, func(i, j int) bool {
		if !items[i].snap.CreatedAt.Equal(items[j].snap.CreatedAt) {
			return items[i].snap.CreatedAt.Before(items[j].snap.CreatedAt)
		}
		return items[i].dec.ReqID < items[j].dec.ReqID
	})

	decisions := make([]Decision, 0, len(items))
	for _, it := range items {
		if hooks != nil {
			<-it.entry.created
			if !it.entry.createFailed.Load() {
				_ = hooks.OnPermissionResolved(it.snap, it.dec)
			}
		}
		decisions = append(decisions, it.dec)
	}
	return decisions
}

// Get returns a snapshot of a permission request (pending, resolved, or cancelled).
func (q *Queue) Get(reqID string) (*Request, bool) {
	q.mu.RLock()
	defer q.mu.RUnlock()
	entry, ok := q.entries[reqID]
	if !ok {
		return nil, false
	}
	return cloneRequest(&entry.req), true
}

// ListPending returns snapshots of all currently pending permission requests,
// ordered oldest-first by CreatedAt (tie-broken by ReqID).
func (q *Queue) ListPending() []*Request {
	return q.listPendingMatching(func(*Request) bool { return true })
}

// ListPendingBySession returns pending permission requests for a specific sessionID.
func (q *Queue) ListPendingBySession(sessionID string) []*Request {
	return q.listPendingMatching(func(r *Request) bool { return r.SessionID == sessionID })
}

func (q *Queue) listPendingMatching(match func(*Request) bool) []*Request {
	q.mu.RLock()
	out := make([]*Request, 0)
	for _, entry := range q.entries {
		if entry.req.Status == StatusPending && match(&entry.req) {
			out = append(out, cloneRequest(&entry.req))
		}
	}
	q.mu.RUnlock()

	sort.Slice(out, func(i, j int) bool {
		if !out[i].CreatedAt.Equal(out[j].CreatedAt) {
			return out[i].CreatedAt.Before(out[j].CreatedAt)
		}
		return out[i].ReqID < out[j].ReqID
	})
	return out
}

// PendingCount returns the number of currently pending permission requests.
func (q *Queue) PendingCount() int {
	q.mu.RLock()
	defer q.mu.RUnlock()
	n := 0
	for _, entry := range q.entries {
		if entry.req.Status == StatusPending {
			n++
		}
	}
	return n
}

// PruneResolved removes resolved/cancelled entries older than olderThan from memory
// to prevent unbounded growth in long-running processes. Pending requests are never pruned.
func (q *Queue) PruneResolved(olderThan time.Duration) int {
	cutoff := q.nowFn().Add(-olderThan)
	q.mu.Lock()
	defer q.mu.Unlock()
	pruned := 0
	for id, entry := range q.entries {
		if entry.req.Status == StatusPending || entry.req.ResolvedAt == nil {
			continue
		}
		if entry.req.ResolvedAt.Before(cutoff) {
			delete(q.entries, id)
			pruned++
		}
	}
	return pruned
}

func hasOption(opts []Option, optionID string) bool {
	for _, o := range opts {
		if o.OptionID == optionID {
			return true
		}
	}
	return false
}

func cloneOptions(opts []Option) []Option {
	if len(opts) == 0 {
		return []Option{}
	}
	cp := make([]Option, len(opts))
	copy(cp, opts)
	return cp
}

func cloneBytes(b json.RawMessage) json.RawMessage {
	if len(b) == 0 {
		return nil
	}
	cp := make(json.RawMessage, len(b))
	copy(cp, b)
	return cp
}

func cloneRequest(r *Request) *Request {
	if r == nil {
		return nil
	}
	cp := *r
	cp.Options = cloneOptions(r.Options)
	cp.RawPayload = cloneBytes(r.RawPayload)
	if r.Decision != nil {
		d := *r.Decision
		cp.Decision = &d
	}
	if r.ResolvedAt != nil {
		t := *r.ResolvedAt
		cp.ResolvedAt = &t
	}
	return &cp
}

func generateReqID() string {
	var b [12]byte
	if _, err := rand.Read(b[:]); err != nil {
		return fmt.Sprintf("perm_%d", time.Now().UnixNano())
	}
	return "perm_" + hex.EncodeToString(b[:])
}
