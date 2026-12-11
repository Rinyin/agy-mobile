package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"strings"
	"time"

	_ "modernc.org/sqlite"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/agentviz"
)

// EffectiveMaxContextWindow is Antigravity's real forced-compaction context ceiling
// (512 KiB = 524,288 tokens), even when upstream ACP reports a 1M (1,048,576) window.
const EffectiveMaxContextWindow int64 = acp.EffectiveMaxContextWindow

var (
	ErrNotFound = errors.New("record not found")
)

const (
	PoolStandard = "standard"
	PoolSandbox  = "sandbox"

	StatusIdle              = "idle"
	StatusRunning           = "running"
	StatusWaitingPermission = "waiting_permission"
	StatusError             = "error"

	PermStatusPending   = "pending"
	PermStatusResolved  = "resolved"
	PermStatusCancelled = "cancelled"

	prefRecentModel               = "recent_model"
	prefRecentThinkingLevel       = "recent_thinking_level"
	prefConfigTemplate            = "session_config_template"
	prefAvailableCommandsTemplate = "session_available_commands_template"
)

// RecentModelConfig holds the most recently used model and thinking intensity
// persisted by the bridge to pre-configure newly created sessions.
type RecentModelConfig struct {
	Model         string `json:"model,omitempty"`
	ThinkingLevel string `json:"thinking_level,omitempty"`
}

// ContextUsage represents a session's context window occupancy and latest turn token breakdown.
type ContextUsage struct {
	UsedTokens           int64   `json:"used_tokens"`
	ContextWindowSize    int64   `json:"context_window_size"`
	RawContextWindowSize int64   `json:"raw_context_window_size,omitempty"`
	UsagePercent         float64 `json:"usage_percent"`
	InputTokens          int64   `json:"input_tokens"`
	OutputTokens         int64   `json:"output_tokens"`
	CachedReadTokens     int64   `json:"cached_read_tokens"`
	CachedWriteTokens    int64   `json:"cached_write_tokens"`
	ThoughtTokens        int64   `json:"thought_tokens"`
	TotalTokens          int64   `json:"total_tokens"`
	UpdatedAt            string  `json:"updated_at"`
}

// ComputeUsagePercent computes rounded 2-decimal percentage clamped to [0, 100]
// (0 when window <= 0 or used <= 0).
func ComputeUsagePercent(used, window int64) float64 {
	if window <= 0 || used <= 0 {
		return 0
	}
	pct := math.Round((float64(used)/float64(window))*10000) / 100
	if pct < 0 {
		return 0
	}
	if pct > 100 {
		return 100
	}
	return pct
}

// NormalizeContextUsage caps ContextWindowSize at EffectiveMaxContextWindow (512K),
// preserves the original larger window in RawContextWindowSize, and recomputes
// UsagePercent cleanly clamped to [0, 100].
func NormalizeContextUsage(u *ContextUsage) {
	if u == nil {
		return
	}
	if u.ContextWindowSize > EffectiveMaxContextWindow {
		if u.RawContextWindowSize <= 0 {
			u.RawContextWindowSize = u.ContextWindowSize
		}
		u.ContextWindowSize = EffectiveMaxContextWindow
	}
	used := u.UsedTokens
	if used <= 0 && u.TotalTokens > 0 {
		used = u.TotalTokens
	}
	if u.ContextWindowSize > 0 {
		u.UsagePercent = ComputeUsagePercent(used, u.ContextWindowSize)
	} else {
		if u.UsagePercent < 0 {
			u.UsagePercent = 0
		} else if u.UsagePercent > 100 {
			u.UsagePercent = 100
		} else {
			u.UsagePercent = math.Round(u.UsagePercent*100) / 100
		}
	}
}

// Session represents a stored ACP session row.
type Session struct {
	SessionID            string          `json:"session_id"`
	ProjectID            string          `json:"project_id"`
	Cwd                  string          `json:"cwd"`
	Pool                 string          `json:"pool"` // standard | sandbox
	Title                string          `json:"title"`
	Pinned               bool            `json:"pinned,omitempty"`
	PinnedAt             string          `json:"pinned_at,omitempty"`
	Archived             bool            `json:"archived,omitempty"`
	ArchivedAt           string          `json:"archived_at,omitempty"`
	Status               string          `json:"status"` // idle | running | waiting_permission | error
	Model                string          `json:"model"`
	ThinkingLevel        string          `json:"thinking_level"`
	Mode                 string          `json:"mode"`
	AutoApproveAll       bool            `json:"auto_approve_all"`
	ParentSessionID      string          `json:"parent_session_id,omitempty"`
	BranchFromSeq        int64           `json:"branch_from_seq,omitempty"`
	BranchLabel          string          `json:"branch_label,omitempty"`
	ACPSessionID         string          `json:"-"`
	ContextSeed          string          `json:"-"`
	ContextUsage         *ContextUsage   `json:"context_usage,omitempty"`
	Metrics              *SessionMetrics `json:"metrics,omitempty"`
	AgentActivityJSON    string          `json:"-"`
	SubagentCount        int             `json:"subagent_count,omitempty"`
	RunningSubagentCount int             `json:"running_subagent_count,omitempty"`
	HasSwarm             bool            `json:"has_swarm,omitempty"`
	SwarmWorkingCount    int             `json:"swarm_working_count,omitempty"`
	SwarmMemberCount     int             `json:"swarm_member_count,omitempty"`
	CreatedAt            time.Time       `json:"created_at"`
	UpdatedAt            time.Time       `json:"updated_at"`
}

// SessionMetaPatch updates only explicitly supplied session metadata.
type SessionMetaPatch struct {
	Title    *string
	Pinned   *bool
	Archived *bool
}

// Event matches the Section 4.3 WebSocket / REST event envelope.
type Event struct {
	Seq       int64           `json:"seq"`
	Ts        string          `json:"ts"`
	SessionID string          `json:"session_id"`
	Type      string          `json:"type"`
	Payload   json.RawMessage `json:"payload"`
}

// PermissionRecord mirrors a permission approval request in SQLite.
type PermissionRecord struct {
	ReqID       string          `json:"req_id"`
	SessionID   string          `json:"session_id"`
	RPCID       string          `json:"rpc_id"`
	RiskLevel   string          `json:"risk_level"` // low | high
	Summary     string          `json:"summary"`
	PayloadJSON json.RawMessage `json:"payload"`
	Status      string          `json:"status"` // pending | resolved | cancelled
	Decision    string          `json:"decision"`
	CreatedAt   time.Time       `json:"created_at"`
	ResolvedAt  *time.Time      `json:"resolved_at,omitempty"`
}

// Attachment represents an uploaded file or image stored outside project git dirs.
type Attachment struct {
	AttachmentID string    `json:"attachment_id"`
	SessionID    string    `json:"session_id"`
	Kind         string    `json:"kind"` // image | file
	Filename     string    `json:"filename"`
	MimeType     string    `json:"mime_type"`
	SizeBytes    int64     `json:"size_bytes"`
	DiskPath     string    `json:"-"`
	CreatedAt    time.Time `json:"created_at"`
}

// Store wraps SQLite WAL persistence for sessions, monotonic events, permissions, and attachments.
type Store struct {
	db *sql.DB
}

// Open opens (or creates) the SQLite WAL database at dbPath and applies migrations.
func Open(dbPath string) (*Store, error) {
	if dbPath != ":memory:" {
		if err := os.MkdirAll(filepath.Dir(dbPath), 0700); err != nil {
			return nil, fmt.Errorf("create db directory: %w", err)
		}
	}

	db, err := sql.Open("sqlite", dbPath)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	// Single writer connection eliminates SQLITE_BUSY contention under concurrent goroutines.
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)
	db.SetConnMaxLifetime(0)

	s := &Store{db: db}
	if err := s.init(); err != nil {
		_ = db.Close()
		return nil, err
	}
	return s, nil
}

// Close closes the underlying database connection.
func (s *Store) Close() error {
	if s == nil || s.db == nil {
		return nil
	}
	return s.db.Close()
}

func (s *Store) init() error {
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()

	pragmas := []string{
		"PRAGMA journal_mode=WAL;",
		"PRAGMA synchronous=NORMAL;",
		"PRAGMA busy_timeout=5000;",
		"PRAGMA foreign_keys=ON;",
	}
	for _, p := range pragmas {
		if _, err := s.db.ExecContext(ctx, p); err != nil {
			return fmt.Errorf("apply pragma %q: %w", p, err)
		}
	}

	schema := `
CREATE TABLE IF NOT EXISTS acp_discovery_quarantine (
    pool TEXT PRIMARY KEY
);
CREATE TABLE IF NOT EXISTS sessions (
    session_id          TEXT PRIMARY KEY,
    project_id          TEXT NOT NULL,
    cwd                 TEXT NOT NULL,
    pool                TEXT NOT NULL DEFAULT 'standard',
    title               TEXT NOT NULL DEFAULT '',
    pinned              INTEGER NOT NULL DEFAULT 0,
    pinned_at           TEXT NOT NULL DEFAULT '',
    archived            INTEGER NOT NULL DEFAULT 0,
    archived_at         TEXT NOT NULL DEFAULT '',
    status              TEXT NOT NULL DEFAULT 'idle',
    model               TEXT DEFAULT '',
    thinking_level      TEXT DEFAULT '',
    mode                TEXT DEFAULT '',
    auto_approve_all    INTEGER NOT NULL DEFAULT 0,
    parent_session_id   TEXT NOT NULL DEFAULT '',
    branch_from_seq     INTEGER NOT NULL DEFAULT 0,
    branch_label        TEXT NOT NULL DEFAULT '',
    acp_session_id      TEXT NOT NULL DEFAULT '',
    context_seed        TEXT NOT NULL DEFAULT '',
    context_usage_json  TEXT NOT NULL DEFAULT '',
    metrics_json        TEXT NOT NULL DEFAULT '',
    agent_activity_json TEXT NOT NULL DEFAULT '',
    created_at          DATETIME NOT NULL,
    updated_at          DATETIME NOT NULL
);

CREATE TABLE IF NOT EXISTS events (
    seq             INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id      TEXT NOT NULL,
    type            TEXT NOT NULL,
    payload_json    TEXT NOT NULL,
    created_at      DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_events_session_seq ON events(session_id, seq);
CREATE INDEX IF NOT EXISTS idx_events_type_seq ON events(type, seq DESC);

CREATE TABLE IF NOT EXISTS permissions (
    req_id          TEXT PRIMARY KEY,
    session_id      TEXT NOT NULL,
    rpc_id          TEXT NOT NULL,
    risk_level      TEXT NOT NULL,
    summary         TEXT NOT NULL,
    payload_json    TEXT NOT NULL,
    status          TEXT NOT NULL,
    decision        TEXT DEFAULT '',
    created_at      DATETIME NOT NULL,
    resolved_at     DATETIME
);
CREATE INDEX IF NOT EXISTS idx_permissions_status ON permissions(status);
CREATE INDEX IF NOT EXISTS idx_permissions_session ON permissions(session_id, status);

CREATE TABLE IF NOT EXISTS attachments (
    attachment_id   TEXT PRIMARY KEY,
    session_id      TEXT NOT NULL,
    kind            TEXT NOT NULL,
    filename        TEXT NOT NULL,
    mime_type       TEXT NOT NULL,
    size_bytes      INTEGER NOT NULL,
    disk_path       TEXT NOT NULL,
    created_at      DATETIME NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_attachments_session ON attachments(session_id);
CREATE INDEX IF NOT EXISTS idx_attachments_created_at ON attachments(created_at);

CREATE TABLE IF NOT EXISTS bridge_preferences (
    key             TEXT PRIMARY KEY,
    value           TEXT NOT NULL DEFAULT '',
    updated_at      DATETIME NOT NULL
);

CREATE TABLE IF NOT EXISTS retired_acp_sessions (
    session_id      TEXT PRIMARY KEY
);
`
	if _, err := s.db.ExecContext(ctx, schema); err != nil {
		return fmt.Errorf("init schema: %w", err)
	}
	if err := s.migrateSessionsContextUsage(ctx); err != nil {
		return err
	}
	return nil
}

// migrateSessionsContextUsage idempotently adds session metadata and context
// columns to legacy sessions tables.
func (s *Store) migrateSessionsContextUsage(ctx context.Context) error {
	rows, err := s.db.QueryContext(ctx, `PRAGMA table_info(sessions);`)
	if err != nil {
		return fmt.Errorf("inspect sessions table_info: %w", err)
	}
	cols := make(map[string]bool)
	for rows.Next() {
		var (
			cid       int
			name      string
			colType   string
			notNull   int
			dfltValue sql.NullString
			pk        int
		)
		if err := rows.Scan(&cid, &name, &colType, &notNull, &dfltValue, &pk); err != nil {
			_ = rows.Close()
			return fmt.Errorf("scan table_info(sessions): %w", err)
		}
		cols[name] = true
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return err
	}
	_ = rows.Close()

	if !cols["context_usage_json"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN context_usage_json TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add context_usage_json: %w", err)
		}
	}
	if !cols["agent_activity_json"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN agent_activity_json TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add agent_activity_json: %w", err)
		}
	}
	if !cols["metrics_json"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN metrics_json TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add metrics_json: %w", err)
		}
	}
	if !cols["auto_approve_all"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN auto_approve_all INTEGER NOT NULL DEFAULT 0;`); err != nil {
			return fmt.Errorf("migrate sessions add auto_approve_all: %w", err)
		}
	}
	if !cols["parent_session_id"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN parent_session_id TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add parent_session_id: %w", err)
		}
	}
	if !cols["branch_from_seq"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN branch_from_seq INTEGER NOT NULL DEFAULT 0;`); err != nil {
			return fmt.Errorf("migrate sessions add branch_from_seq: %w", err)
		}
	}
	if !cols["branch_label"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN branch_label TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add branch_label: %w", err)
		}
	}
	if !cols["acp_session_id"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN acp_session_id TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add acp_session_id: %w", err)
		}
	}
	if !cols["context_seed"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN context_seed TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add context_seed: %w", err)
		}
	}
	if !cols["pinned"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0;`); err != nil {
			return fmt.Errorf("migrate sessions add pinned: %w", err)
		}
	}
	if !cols["pinned_at"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN pinned_at TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add pinned_at: %w", err)
		}
	}
	if !cols["archived"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN archived INTEGER NOT NULL DEFAULT 0;`); err != nil {
			return fmt.Errorf("migrate sessions add archived: %w", err)
		}
	}
	if !cols["archived_at"] {
		if _, err := s.db.ExecContext(ctx, `ALTER TABLE sessions ADD COLUMN archived_at TEXT NOT NULL DEFAULT '';`); err != nil {
			return fmt.Errorf("migrate sessions add archived_at: %w", err)
		}
	}
	return nil
}

// UpsertSession inserts or updates a session record, preserving pin/archive
// metadata on existing rows.
func (s *Store) UpsertSession(ctx context.Context, sess Session) error {
	return upsertSession(ctx, s.db, sess)
}

func upsertSession(ctx context.Context, qer contextExecer, sess Session) error {
	now := time.Now().UTC()
	if sess.Pool == "" {
		sess.Pool = PoolStandard
	}
	if sess.Status == "" {
		sess.Status = StatusIdle
	}
	if sess.CreatedAt.IsZero() {
		sess.CreatedAt = now
	}
	if sess.UpdatedAt.IsZero() {
		sess.UpdatedAt = now
	}

	var usageJSON string
	if sess.ContextUsage != nil {
		normalized := *sess.ContextUsage
		NormalizeContextUsage(&normalized)
		if b, err := json.Marshal(&normalized); err == nil {
			usageJSON = string(b)
		}
	}
	var metricsJSON string
	if sess.Metrics != nil {
		if b, err := json.Marshal(sess.Metrics); err == nil {
			metricsJSON = string(b)
		}
	}
	autoApproveInt := 0
	if sess.AutoApproveAll {
		autoApproveInt = 1
	}

	const q = `
INSERT INTO sessions (
    session_id, project_id, cwd, pool, title, status, model, thinking_level, mode, auto_approve_all,
    parent_session_id, branch_from_seq, branch_label, acp_session_id, context_seed,
    context_usage_json, metrics_json, agent_activity_json, created_at, updated_at,
    pinned, pinned_at, archived, archived_at
) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(session_id) DO UPDATE SET
    project_id          = excluded.project_id,
    cwd                 = excluded.cwd,
    pool                = excluded.pool,
    title               = CASE WHEN excluded.title != '' THEN excluded.title ELSE sessions.title END,
    status              = excluded.status,
    model               = CASE WHEN excluded.model != '' THEN excluded.model ELSE sessions.model END,
    thinking_level      = CASE WHEN excluded.thinking_level != '' THEN excluded.thinking_level ELSE sessions.thinking_level END,
    mode                = CASE WHEN excluded.mode != '' THEN excluded.mode ELSE sessions.mode END,
    auto_approve_all    = CASE WHEN excluded.auto_approve_all != 0 THEN 1 ELSE sessions.auto_approve_all END,
    parent_session_id   = CASE WHEN excluded.parent_session_id != '' THEN excluded.parent_session_id ELSE sessions.parent_session_id END,
    branch_from_seq     = CASE WHEN excluded.branch_from_seq != 0 THEN excluded.branch_from_seq ELSE sessions.branch_from_seq END,
    branch_label        = CASE WHEN excluded.branch_label != '' THEN excluded.branch_label ELSE sessions.branch_label END,
    acp_session_id      = CASE WHEN excluded.acp_session_id != '' THEN excluded.acp_session_id ELSE sessions.acp_session_id END,
    context_seed        = CASE WHEN excluded.context_seed != '' THEN excluded.context_seed ELSE sessions.context_seed END,
    context_usage_json  = CASE WHEN excluded.context_usage_json != '' THEN excluded.context_usage_json ELSE sessions.context_usage_json END,
    metrics_json        = CASE WHEN excluded.metrics_json != '' THEN excluded.metrics_json ELSE sessions.metrics_json END,
    agent_activity_json = CASE WHEN excluded.agent_activity_json != '' THEN excluded.agent_activity_json ELSE sessions.agent_activity_json END,
    updated_at          = excluded.updated_at;
`
	_, err := qer.ExecContext(ctx, q,
		sess.SessionID,
		sess.ProjectID,
		sess.Cwd,
		sess.Pool,
		sess.Title,
		sess.Status,
		sess.Model,
		sess.ThinkingLevel,
		sess.Mode,
		autoApproveInt,
		sess.ParentSessionID,
		sess.BranchFromSeq,
		sess.BranchLabel,
		sess.ACPSessionID,
		sess.ContextSeed,
		usageJSON,
		metricsJSON,
		sess.AgentActivityJSON,
		sess.CreatedAt.UTC().Format(time.RFC3339Nano),
		sess.UpdatedAt.UTC().Format(time.RFC3339Nano),
		sess.Pinned,
		sess.PinnedAt,
		sess.Archived,
		sess.ArchivedAt,
	)
	if err != nil {
		return fmt.Errorf("upsert session %s: %w", sess.SessionID, err)
	}
	return nil
}

const sessionSelectColumns = `session_id, project_id, cwd, pool, title, status, model, thinking_level, mode, auto_approve_all, parent_session_id, branch_from_seq, branch_label, acp_session_id, context_seed, context_usage_json, metrics_json, agent_activity_json, created_at, updated_at, pinned, pinned_at, archived, archived_at`

// GetSession fetches a single session by ID.
func (s *Store) GetSession(ctx context.Context, sessionID string) (*Session, error) {
	const q = `SELECT ` + sessionSelectColumns + ` FROM sessions WHERE session_id = ?;`
	row := s.db.QueryRowContext(ctx, q, sessionID)
	sess, err := scanSession(row)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("get session %s: %w", sessionID, err)
	}
	return &sess, nil
}

// ListSessions lists sessions, optionally filtered by projectID.
// When projectID is "", returns all sessions (including projectless CLI sessions).
// When projectID is "_none" or "__none__", returns only projectless CLI sessions (project_id = ”).
// Includes archived sessions; active sessions are ordered first, then pinned sessions.
func (s *Store) ListSessions(ctx context.Context, projectID string) ([]Session, error) {
	return s.ListSessionsFiltered(ctx, projectID, true)
}

// ListSessionsFiltered lists sessions with optional project and archive filters.
// Project filters follow the same conventions as ListSessions.
func (s *Store) ListSessionsFiltered(ctx context.Context, projectID string, includeArchived bool) ([]Session, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	var filters []string
	var args []any
	switch projectID {
	case "":
	case "_none", "__none__":
		filters = append(filters, "project_id = ''")
	default:
		filters = append(filters, "project_id = ?")
		args = append(args, projectID)
	}
	if !includeArchived {
		filters = append(filters, "archived = 0")
	}
	q := `SELECT ` + sessionSelectColumns + ` FROM sessions`
	if len(filters) > 0 {
		q += " WHERE " + strings.Join(filters, " AND ")
	}
	q += ` ORDER BY CASE status WHEN 'waiting_permission' THEN 0 WHEN 'running' THEN 1 ELSE 2 END ASC,
    pinned DESC, pinned_at DESC, updated_at DESC;`
	rows, err := s.db.QueryContext(ctx, q, args...)
	if err != nil {
		return nil, fmt.Errorf("list sessions: %w", err)
	}
	defer rows.Close()

	out := make([]Session, 0)
	for rows.Next() {
		sess, err := scanSession(rows)
		if err != nil {
			return nil, fmt.Errorf("scan session: %w", err)
		}
		out = append(out, sess)
	}
	return out, rows.Err()
}

// UpdateSessionStatus updates a session's status and updated_at timestamp.
func (s *Store) UpdateSessionStatus(ctx context.Context, sessionID, status string) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	res, err := s.db.ExecContext(ctx, `UPDATE sessions SET status = ?, updated_at = ? WHERE session_id = ?;`, status, now, sessionID)
	if err != nil {
		return fmt.Errorf("update session status: %w", err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// UpdateSessionConfig updates non-empty model/thinking_level/mode values on a session.
func (s *Store) UpdateSessionConfig(ctx context.Context, sessionID, model, thinkingLevel, mode string) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	const q = `
UPDATE sessions SET
    model          = CASE WHEN ? != '' THEN ? ELSE model END,
    thinking_level = CASE WHEN ? != '' THEN ? ELSE thinking_level END,
    mode           = CASE WHEN ? != '' THEN ? ELSE mode END,
    updated_at     = ?
WHERE session_id = ?;`
	res, err := s.db.ExecContext(ctx, q, model, model, thinkingLevel, thinkingLevel, mode, mode, now, sessionID)
	if err != nil {
		return fmt.Errorf("update session config: %w", err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// UpdateSessionTitle updates a session's display title.
func (s *Store) UpdateSessionTitle(ctx context.Context, sessionID, title string) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	res, err := s.db.ExecContext(ctx, `UPDATE sessions SET title = ?, updated_at = ? WHERE session_id = ?;`, title, now, sessionID)
	if err != nil {
		return fmt.Errorf("update session title: %w", err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// UpdateSessionMeta updates display metadata without treating pin/archive changes
// as session activity. Repeated pin/archive requests preserve their timestamps.
func (s *Store) UpdateSessionMeta(ctx context.Context, sessionID string, patch SessionMetaPatch) (*Session, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, fmt.Errorf("begin session meta tx: %w", err)
	}
	defer tx.Rollback()
	const selectQuery = `SELECT ` + sessionSelectColumns + ` FROM sessions WHERE session_id = ?;`
	sess, err := scanSession(tx.QueryRowContext(ctx, selectQuery, sessionID))
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("read session meta %s: %w", sessionID, err)
	}

	now := time.Now().UTC()
	nowStr := now.Format(time.RFC3339Nano)
	titleChanged := false
	if patch.Title != nil {
		title := strings.TrimSpace(*patch.Title)
		if title != sess.Title {
			sess.Title = title
			sess.UpdatedAt = now
			titleChanged = true
		}
	}
	if patch.Pinned != nil {
		if *patch.Pinned {
			if !sess.Pinned || sess.PinnedAt == "" {
				sess.PinnedAt = nowStr
			}
		} else {
			sess.PinnedAt = ""
		}
		sess.Pinned = *patch.Pinned
	}
	if patch.Archived != nil {
		if *patch.Archived {
			if !sess.Archived || sess.ArchivedAt == "" {
				sess.ArchivedAt = nowStr
			}
		} else {
			sess.ArchivedAt = ""
		}
		sess.Archived = *patch.Archived
	}
	if _, err := tx.ExecContext(ctx, `
UPDATE sessions SET title = ?, pinned = ?, pinned_at = ?, archived = ?, archived_at = ?,
    updated_at = CASE WHEN ? THEN ? ELSE updated_at END
WHERE session_id = ?;`, sess.Title, sess.Pinned, sess.PinnedAt, sess.Archived, sess.ArchivedAt,
		titleChanged, nowStr, sessionID); err != nil {
		return nil, fmt.Errorf("update session meta %s: %w", sessionID, err)
	}
	if err := tx.Commit(); err != nil {
		return nil, fmt.Errorf("commit session meta tx: %w", err)
	}
	return &sess, nil
}

// UpdateSessionDiscoveryMeta updates discovery-managed metadata (project_id, cwd, pool, and
// empty title) without modifying user titles, pin/archive metadata, active turn status,
// model config, usage, or agent activity.
func (s *Store) UpdateSessionDiscoveryMeta(ctx context.Context, sessionID, projectID, cwd, pool, title string) error {
	if pool == "" {
		pool = PoolStandard
	}
	const q = `
UPDATE sessions SET
    project_id = ?,
    cwd        = ?,
    pool       = CASE WHEN pool = 'sandbox' THEN pool ELSE ? END,
    title      = CASE WHEN title = '' AND ? != '' THEN ? ELSE title END
WHERE session_id = ?;`
	res, err := s.db.ExecContext(ctx, q, projectID, cwd, pool, title, title, sessionID)
	if err != nil {
		return fmt.Errorf("update session discovery meta %s: %w", sessionID, err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// UpdateSessionContextUsage merges incoming usage_update window metrics and/or prompt token
// breakdown into a session's persisted ContextUsage and returns the merged snapshot.
func (s *Store) UpdateSessionContextUsage(ctx context.Context, sessionID string, patch ContextUsage) (*ContextUsage, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, fmt.Errorf("begin context usage tx: %w", err)
	}
	defer tx.Rollback()

	var existingJSON string
	err = tx.QueryRowContext(ctx, `SELECT context_usage_json FROM sessions WHERE session_id = ?;`, sessionID).Scan(&existingJSON)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("read session context usage %s: %w", sessionID, err)
	}

	var cur ContextUsage
	if existingJSON != "" {
		_ = json.Unmarshal([]byte(existingJSON), &cur)
	}

	if patch.ContextWindowSize > 0 {
		cur.ContextWindowSize = patch.ContextWindowSize
		if patch.RawContextWindowSize > 0 {
			cur.RawContextWindowSize = patch.RawContextWindowSize
		} else if patch.ContextWindowSize <= EffectiveMaxContextWindow {
			cur.RawContextWindowSize = 0
		} else {
			cur.RawContextWindowSize = patch.ContextWindowSize
		}
	} else if patch.RawContextWindowSize > 0 {
		cur.RawContextWindowSize = patch.RawContextWindowSize
	}
	if patch.UsedTokens > 0 {
		cur.UsedTokens = patch.UsedTokens
	}

	hasBreakdown := patch.InputTokens > 0 || patch.OutputTokens > 0 ||
		patch.CachedReadTokens > 0 || patch.CachedWriteTokens > 0 ||
		patch.ThoughtTokens > 0 || patch.TotalTokens > 0
	if hasBreakdown {
		cur.InputTokens = patch.InputTokens
		cur.OutputTokens = patch.OutputTokens
		cur.CachedReadTokens = patch.CachedReadTokens
		cur.CachedWriteTokens = patch.CachedWriteTokens
		cur.ThoughtTokens = patch.ThoughtTokens
		cur.TotalTokens = patch.TotalTokens
		if cur.UsedTokens == 0 && patch.TotalTokens > 0 {
			cur.UsedTokens = patch.TotalTokens
		}
	}

	if cur.ContextWindowSize <= 0 && patch.UsagePercent > 0 {
		cur.UsagePercent = patch.UsagePercent
	}
	NormalizeContextUsage(&cur)

	if patch.UpdatedAt != "" {
		cur.UpdatedAt = patch.UpdatedAt
	} else {
		cur.UpdatedAt = time.Now().UTC().Format(time.RFC3339)
	}

	mergedBytes, err := json.Marshal(cur)
	if err != nil {
		return nil, fmt.Errorf("marshal merged context usage: %w", err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	if _, err := tx.ExecContext(ctx,
		`UPDATE sessions SET context_usage_json = ?, updated_at = ? WHERE session_id = ?;`,
		string(mergedBytes), now, sessionID,
	); err != nil {
		return nil, fmt.Errorf("update session context usage %s: %w", sessionID, err)
	}

	if err := tx.Commit(); err != nil {
		return nil, fmt.Errorf("commit context usage tx: %w", err)
	}
	return &cur, nil
}

// UpdateSessionAutoApproveAll explicitly sets auto_approve_all (0/1) on a session row.
func (s *Store) UpdateSessionAutoApproveAll(ctx context.Context, sessionID string, enabled bool) error {
	val := 0
	if enabled {
		val = 1
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	res, err := s.db.ExecContext(ctx,
		`UPDATE sessions SET auto_approve_all = ?, updated_at = ? WHERE session_id = ?;`,
		val, now, sessionID,
	)
	if err != nil {
		return fmt.Errorf("update session auto_approve_all %s: %w", sessionID, err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// UpdateSessionACPBinding explicitly updates a session's backing official ACP session ID
// and one-shot context_seed (used by rewind and fork).
func (s *Store) UpdateSessionACPBinding(ctx context.Context, sessionID, acpSessionID, contextSeed string) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	res, err := s.db.ExecContext(ctx,
		`UPDATE sessions SET acp_session_id = ?, context_seed = ?, updated_at = ? WHERE session_id = ?;`,
		acpSessionID, contextSeed, now, sessionID,
	)
	if err != nil {
		return fmt.Errorf("update session acp binding %s: %w", sessionID, err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// ClearSessionContextSeed clears a session's one-shot context_seed after it has been sent once.
func (s *Store) ClearSessionContextSeed(ctx context.Context, sessionID string) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	_, err := s.db.ExecContext(ctx,
		`UPDATE sessions SET context_seed = '', updated_at = ? WHERE session_id = ?;`,
		now, sessionID,
	)
	if err != nil {
		return fmt.Errorf("clear session context seed %s: %w", sessionID, err)
	}
	return nil
}

// DeleteSessionEventsFromSeq deletes all stored events for sessionID with seq >= fromSeq.
func (s *Store) DeleteSessionEventsFromSeq(ctx context.Context, sessionID string, fromSeq int64) (int64, error) {
	res, err := s.db.ExecContext(ctx,
		`DELETE FROM events WHERE session_id = ? AND seq >= ?;`,
		sessionID, fromSeq,
	)
	if err != nil {
		return 0, fmt.Errorf("delete session events from seq %d: %w", fromSeq, err)
	}
	n, _ := res.RowsAffected()
	return n, nil
}

// ListSessionEventsAll returns all events for sessionID ordered ascending by seq.
func (s *Store) ListSessionEventsAll(ctx context.Context, sessionID string) ([]Event, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT seq, session_id, type, payload_json, created_at FROM events WHERE session_id = ? AND type NOT IN ('session.created', 'session.deleted') ORDER BY seq ASC;`,
		sessionID,
	)
	if err != nil {
		return nil, fmt.Errorf("list all session events: %w", err)
	}
	defer rows.Close()
	return scanEvents(rows)
}

// ListSessionEventsUpTo returns events for sessionID with seq <= upToSeq (or all if upToSeq <= 0), ordered ascending.
func (s *Store) ListSessionEventsUpTo(ctx context.Context, sessionID string, upToSeq int64) ([]Event, error) {
	if upToSeq <= 0 {
		return s.ListSessionEventsAll(ctx, sessionID)
	}
	rows, err := s.db.QueryContext(ctx,
		`SELECT seq, session_id, type, payload_json, created_at FROM events WHERE session_id = ? AND seq <= ? AND type NOT IN ('session.created', 'session.deleted') ORDER BY seq ASC;`,
		sessionID, upToSeq,
	)
	if err != nil {
		return nil, fmt.Errorf("list session events up to %d: %w", upToSeq, err)
	}
	defer rows.Close()
	return scanEvents(rows)
}

// CopySessionEventsUpToSeq copies events for srcSessionID (with seq <= upToSeq when upToSeq > 0, else all)
// into dstSessionID preserving event type, payload, and timestamps, returning (copiedCount, maxCopiedSrcSeq, err).
func (s *Store) CopySessionEventsUpToSeq(ctx context.Context, srcSessionID, dstSessionID string, upToSeq int64) (int, int64, error) {
	srcEvents, err := s.ListSessionEventsUpTo(ctx, srcSessionID, upToSeq)
	if err != nil {
		return 0, 0, err
	}
	if len(srcEvents) == 0 {
		return 0, 0, nil
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, 0, fmt.Errorf("begin copy session events tx: %w", err)
	}
	defer tx.Rollback()

	copied, maxSrcSeq, err := copySessionEvents(ctx, tx, dstSessionID, srcEvents)
	if err != nil {
		return 0, 0, err
	}
	if err := tx.Commit(); err != nil {
		return 0, 0, fmt.Errorf("commit copy session events tx: %w", err)
	}
	return copied, maxSrcSeq, nil
}

func copySessionEvents(ctx context.Context, qer contextExecer, dstSessionID string, srcEvents []Event) (int, int64, error) {
	var maxSrcSeq int64
	copied := 0
	for _, ev := range srcEvents {
		// Session lifecycle events belong to the source, not the new branch.
		switch ev.Type {
		case "session.created", "session.rewound", "session.deleted":
			continue
		}
		payload := ev.Payload
		if ev.Type == "turn.completed" {
			var fields map[string]json.RawMessage
			if json.Unmarshal(payload, &fields) == nil {
				delete(fields, "session_metrics")
				if cleaned, err := json.Marshal(fields); err == nil {
					payload = cleaned
				}
			}
		}
		if _, err := qer.ExecContext(ctx, `INSERT INTO events (session_id, type, payload_json, created_at) VALUES (?, ?, ?, ?);`, dstSessionID, ev.Type, string(payload), ev.Ts); err != nil {
			return 0, 0, fmt.Errorf("copy event seq %d: %w", ev.Seq, err)
		}
		copied++
		if ev.Seq > maxSrcSeq {
			maxSrcSeq = ev.Seq
		}
	}
	return copied, maxSrcSeq, nil
}

// LastUserMessage returns the latest user_message text recorded in turn.started or user_message_chunk
// events for sessionID (or "" if none exists).
func (s *Store) LastUserMessage(ctx context.Context, sessionID string) (string, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT type, payload_json FROM events WHERE session_id = ? AND type IN ('turn.started', 'session.update') ORDER BY seq DESC LIMIT 50;`,
		sessionID,
	)
	if err != nil {
		return "", err
	}
	defer rows.Close()

	for rows.Next() {
		var evType, payloadStr string
		if err := rows.Scan(&evType, &payloadStr); err != nil {
			return "", err
		}
		if evType == "turn.started" {
			var p struct {
				UserMessage string `json:"user_message"`
			}
			if json.Unmarshal([]byte(payloadStr), &p) == nil && p.UserMessage != "" {
				return p.UserMessage, nil
			}
		} else if evType == "session.update" {
			var p struct {
				Kind string `json:"kind"`
				Text string `json:"text"`
			}
			if json.Unmarshal([]byte(payloadStr), &p) == nil && p.Kind == "user_message_chunk" && p.Text != "" {
				return p.Text, nil
			}
		}
	}
	return "", rows.Err()
}

// RecordSessionTurnMetrics atomically accumulates a completed turn's TurnMetrics into
// sessions.metrics_json and returns the updated cumulative SessionMetrics snapshot.
func (s *Store) RecordSessionTurnMetrics(ctx context.Context, sessionID string, tm TurnMetrics) (*SessionMetrics, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, fmt.Errorf("begin session metrics tx: %w", err)
	}
	defer tx.Rollback()

	metrics, err := recordSessionTurnMetrics(ctx, tx, sessionID, tm)
	if err != nil {
		return nil, err
	}
	if err := tx.Commit(); err != nil {
		return nil, fmt.Errorf("commit session metrics tx: %w", err)
	}
	return metrics, nil
}

func recordSessionTurnMetrics(ctx context.Context, tx *sql.Tx, sessionID string, tm TurnMetrics) (*SessionMetrics, error) {
	var existingJSON string
	err := tx.QueryRowContext(ctx, `SELECT metrics_json FROM sessions WHERE session_id = ?;`, sessionID).Scan(&existingJSON)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("read session metrics %s: %w", sessionID, err)
	}

	var cur *SessionMetrics
	if existingJSON != "" {
		var parsed SessionMetrics
		if json.Unmarshal([]byte(existingJSON), &parsed) == nil {
			cur = &parsed
		}
	}
	if cur == nil || cur.Samples == nil {
		events, err := readSessionMetricEvents(ctx, tx, sessionID)
		if err != nil {
			return nil, err
		}
		if replayed := SessionMetricsFromEvents(events); replayed != nil {
			cur = replayed
		}
	}

	merged := AccumulateSessionMetrics(cur, tm)
	mergedBytes, err := json.Marshal(&merged)
	if err != nil {
		return nil, fmt.Errorf("marshal session metrics: %w", err)
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	if _, err := tx.ExecContext(ctx,
		`UPDATE sessions SET metrics_json = ?, updated_at = ? WHERE session_id = ?;`,
		string(mergedBytes), now, sessionID,
	); err != nil {
		return nil, fmt.Errorf("update session metrics %s: %w", sessionID, err)
	}
	return &merged, nil
}

// GetSessionAgentActivityJSON returns the raw stored agent_activity_json for a session.
func (s *Store) GetSessionAgentActivityJSON(ctx context.Context, sessionID string) (string, error) {
	var raw string
	err := s.db.QueryRowContext(ctx, `SELECT agent_activity_json FROM sessions WHERE session_id = ?;`, sessionID).Scan(&raw)
	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrNotFound
	}
	if err != nil {
		return "", fmt.Errorf("get session agent activity %s: %w", sessionID, err)
	}
	return raw, nil
}

// UpdateSessionAgentActivityJSON persists serialized agent_activity_json on a session row.
func (s *Store) UpdateSessionAgentActivityJSON(ctx context.Context, sessionID, activityJSON string) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	res, err := s.db.ExecContext(ctx,
		`UPDATE sessions SET agent_activity_json = ?, updated_at = ? WHERE session_id = ?;`,
		activityJSON, now, sessionID,
	)
	if err != nil {
		return fmt.Errorf("update session agent activity %s: %w", sessionID, err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// DeleteSession removes a session and cleans up its stored events, permissions, and attachment files.
func (s *Store) DeleteSession(ctx context.Context, sessionID string) error {
	_, err := s.deleteSession(ctx, sessionID, false, "")
	return err
}

// DeleteSessionWithEvent records the deletion for connected and reconnecting clients.
func (s *Store) DeleteSessionWithEvent(ctx context.Context, sessionID, acpID string) (Event, error) {
	return s.deleteSession(ctx, sessionID, true, acpID)
}

func (s *Store) deleteSession(ctx context.Context, sessionID string, publish bool, acpID string) (Event, error) {
	atts, err := s.ListSessionAttachments(ctx, sessionID)
	if err != nil {
		return Event{}, err
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Event{}, fmt.Errorf("begin delete session tx: %w", err)
	}
	defer tx.Rollback()

	res, err := tx.ExecContext(ctx, `DELETE FROM sessions WHERE session_id = ?;`, sessionID)
	if err != nil {
		return Event{}, fmt.Errorf("delete session: %w", err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return Event{}, ErrNotFound
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM events WHERE session_id = ?;`, sessionID); err != nil {
		return Event{}, fmt.Errorf("delete session events: %w", err)
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM permissions WHERE session_id = ?;`, sessionID); err != nil {
		return Event{}, fmt.Errorf("delete session permissions: %w", err)
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM attachments WHERE session_id = ?;`, sessionID); err != nil {
		return Event{}, fmt.Errorf("delete session attachments: %w", err)
	}
	var ev Event
	if publish {
		if err := recordRetiredACPSession(ctx, tx, acpID); err != nil {
			return Event{}, err
		}
		ev, err = appendEvent(ctx, tx, sessionID, "session.deleted", nil)
		if err != nil {
			return Event{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return Event{}, err
	}
	for _, a := range atts {
		if a.DiskPath != "" {
			_ = os.Remove(a.DiskPath)
		}
	}
	return ev, nil
}

// CountActiveSessions returns the count of sessions currently running or waiting for permission.
func (s *Store) CountActiveSessions(ctx context.Context) (int, error) {
	var count int
	err := s.db.QueryRowContext(ctx,
		`SELECT COUNT(*) FROM sessions WHERE status IN ('running', 'waiting_permission');`,
	).Scan(&count)
	return count, err
}

// CountActiveSessionsByProject returns active session counts grouped by project_id.
func (s *Store) CountActiveSessionsByProject(ctx context.Context) (map[string]int, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT project_id, COUNT(*) FROM sessions WHERE status IN ('running', 'waiting_permission') GROUP BY project_id;`,
	)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	counts := make(map[string]int)
	for rows.Next() {
		var pid string
		var cnt int
		if err := rows.Scan(&pid, &cnt); err != nil {
			return nil, err
		}
		counts[pid] = cnt
	}
	return counts, rows.Err()
}

// ResetStaleRunningSessions marks any sessions left in running/waiting_permission from a previous crash as idle
// and reconciles stale "working"/"running" Swarm/subagent states in persisted agent_activity_json.
func (s *Store) ResetStaleRunningSessions(ctx context.Context) error {
	now := time.Now().UTC()
	nowStr := now.Format(time.RFC3339Nano)

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return fmt.Errorf("begin reset stale sessions tx: %w", err)
	}
	defer tx.Rollback()

	if _, err := tx.ExecContext(ctx,
		`UPDATE sessions SET status = 'idle', updated_at = ? WHERE status IN ('running', 'waiting_permission');`,
		nowStr,
	); err != nil {
		return fmt.Errorf("reset stale session statuses: %w", err)
	}

	rows, err := tx.QueryContext(ctx, `SELECT session_id, agent_activity_json FROM sessions WHERE agent_activity_json != '';`)
	if err != nil {
		return fmt.Errorf("scan session agent activity for idle reset: %w", err)
	}
	type pendingUpdate struct {
		sessionID string
		rawJSON   string
	}
	var updates []pendingUpdate
	for rows.Next() {
		var sid, raw string
		if err := rows.Scan(&sid, &raw); err != nil {
			_ = rows.Close()
			return fmt.Errorf("scan session agent activity row: %w", err)
		}
		act := agentviz.UnmarshalActivity(raw)
		if agentviz.ReconcileIdle(act, now) {
			if marshaled, merr := agentviz.MarshalActivity(act); merr == nil {
				updates = append(updates, pendingUpdate{sessionID: sid, rawJSON: marshaled})
			}
		}
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return err
	}
	_ = rows.Close()

	for _, u := range updates {
		if _, err := tx.ExecContext(ctx,
			`UPDATE sessions SET agent_activity_json = ?, updated_at = ? WHERE session_id = ?;`,
			u.rawJSON, nowStr, u.sessionID,
		); err != nil {
			return fmt.Errorf("persist reconciled agent activity for %s: %w", u.sessionID, err)
		}
	}

	return tx.Commit()
}

// AppendEvent inserts a new event into the global monotonic stream and returns the saved Event.
func (s *Store) AppendEvent(ctx context.Context, sessionID, eventType string, payload any) (Event, error) {
	return appendEvent(ctx, s.db, sessionID, eventType, payload)
}

func appendEvent(ctx context.Context, qer contextExecer, sessionID, eventType string, payload any) (Event, error) {
	var raw json.RawMessage
	switch v := payload.(type) {
	case nil:
		raw = json.RawMessage(`{}`)
	case json.RawMessage:
		if len(v) == 0 {
			raw = json.RawMessage(`{}`)
		} else {
			raw = v
		}
	case []byte:
		if len(v) == 0 {
			raw = json.RawMessage(`{}`)
		} else {
			raw = json.RawMessage(v)
		}
	default:
		b, err := json.Marshal(v)
		if err != nil {
			return Event{}, fmt.Errorf("marshal event payload: %w", err)
		}
		raw = b
	}

	ts := time.Now().UTC().Format(time.RFC3339Nano)
	res, err := qer.ExecContext(ctx,
		`INSERT INTO events (session_id, type, payload_json, created_at) VALUES (?, ?, ?, ?);`,
		sessionID, eventType, string(raw), ts,
	)
	if err != nil {
		return Event{}, fmt.Errorf("insert event: %w", err)
	}
	seq, err := res.LastInsertId()
	if err != nil {
		return Event{}, fmt.Errorf("read event seq: %w", err)
	}

	return Event{
		Seq:       seq,
		Ts:        ts,
		SessionID: sessionID,
		Type:      eventType,
		Payload:   raw,
	}, nil
}

// ListEventsAfter returns global events with seq > afterSeq ordered ascending.
func (s *Store) ListEventsAfter(ctx context.Context, afterSeq int64, limit int) ([]Event, error) {
	if limit <= 0 {
		limit = 500
	}
	rows, err := s.db.QueryContext(ctx,
		`SELECT seq, session_id, type, payload_json, created_at FROM events WHERE seq > ? ORDER BY seq ASC LIMIT ?;`,
		afterSeq, limit,
	)
	if err != nil {
		return nil, fmt.Errorf("list events after %d: %w", afterSeq, err)
	}
	defer rows.Close()
	return scanEvents(rows)
}

// ListSessionEvents returns events for a specific session with seq > afterSeq ordered ascending.
func (s *Store) ListSessionEvents(ctx context.Context, sessionID string, afterSeq int64, limit int) ([]Event, error) {
	if limit <= 0 {
		limit = 200
	}
	rows, err := s.db.QueryContext(ctx,
		`SELECT seq, session_id, type, payload_json, created_at FROM events WHERE session_id = ? AND seq > ? AND type NOT IN ('session.created', 'session.deleted') ORDER BY seq ASC LIMIT ?;`,
		sessionID, afterSeq, limit,
	)
	if err != nil {
		return nil, fmt.Errorf("list session events: %w", err)
	}
	defer rows.Close()
	return scanEvents(rows)
}

// LatestSeq returns the highest event sequence number issued so far.
func (s *Store) LatestSeq(ctx context.Context) (int64, error) {
	var maxEvents int64
	if err := s.db.QueryRowContext(ctx, `SELECT COALESCE(MAX(seq), 0) FROM events;`).Scan(&maxEvents); err != nil {
		return 0, err
	}
	var seqTable int64
	_ = s.db.QueryRowContext(ctx, `SELECT COALESCE(seq, 0) FROM sqlite_sequence WHERE name = 'events';`).Scan(&seqTable)
	if seqTable > maxEvents {
		return seqTable, nil
	}
	return maxEvents, nil
}

// SavePermission inserts or replaces a permission request record.
func (s *Store) SavePermission(ctx context.Context, rec PermissionRecord) error {
	if rec.CreatedAt.IsZero() {
		rec.CreatedAt = time.Now().UTC()
	}
	if rec.Status == "" {
		rec.Status = PermStatusPending
	}
	payload := string(rec.PayloadJSON)
	if payload == "" {
		payload = "{}"
	}
	var resolvedAt any
	if rec.ResolvedAt != nil && !rec.ResolvedAt.IsZero() {
		resolvedAt = rec.ResolvedAt.UTC().Format(time.RFC3339Nano)
	}

	const q = `
INSERT INTO permissions (req_id, session_id, rpc_id, risk_level, summary, payload_json, status, decision, created_at, resolved_at)
VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
ON CONFLICT(req_id) DO UPDATE SET
    status      = excluded.status,
    decision    = excluded.decision,
    resolved_at = excluded.resolved_at;`
	_, err := s.db.ExecContext(ctx, q,
		rec.ReqID, rec.SessionID, rec.RPCID, rec.RiskLevel, rec.Summary, payload,
		rec.Status, rec.Decision, rec.CreatedAt.UTC().Format(time.RFC3339Nano), resolvedAt,
	)
	if err != nil {
		return fmt.Errorf("save permission %s: %w", rec.ReqID, err)
	}
	return nil
}

// ResolvePermission marks a permission record resolved or cancelled.
func (s *Store) ResolvePermission(ctx context.Context, reqID, status, decision string, resolvedAt time.Time) error {
	if resolvedAt.IsZero() {
		resolvedAt = time.Now().UTC()
	}
	res, err := s.db.ExecContext(ctx,
		`UPDATE permissions SET status = ?, decision = ?, resolved_at = ? WHERE req_id = ?;`,
		status, decision, resolvedAt.UTC().Format(time.RFC3339Nano), reqID,
	)
	if err != nil {
		return fmt.Errorf("resolve permission %s: %w", reqID, err)
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	return nil
}

// GetPermission retrieves a permission record by reqID.
func (s *Store) GetPermission(ctx context.Context, reqID string) (*PermissionRecord, error) {
	const q = `
SELECT req_id, session_id, rpc_id, risk_level, summary, payload_json, status, decision, created_at, resolved_at
FROM permissions WHERE req_id = ?;`
	row := s.db.QueryRowContext(ctx, q, reqID)
	rec, err := scanPermission(row)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("get permission %s: %w", reqID, err)
	}
	return &rec, nil
}

// ListPendingPermissions lists all permissions with status = 'pending'.
func (s *Store) ListPendingPermissions(ctx context.Context) ([]PermissionRecord, error) {
	const q = `
SELECT req_id, session_id, rpc_id, risk_level, summary, payload_json, status, decision, created_at, resolved_at
FROM permissions WHERE status = 'pending' ORDER BY created_at ASC;`
	rows, err := s.db.QueryContext(ctx, q)
	if err != nil {
		return nil, fmt.Errorf("list pending permissions: %w", err)
	}
	defer rows.Close()

	out := make([]PermissionRecord, 0)
	for rows.Next() {
		rec, err := scanPermission(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, rec)
	}
	return out, rows.Err()
}

// CancelSessionPermissions marks all pending permissions for a session as cancelled.
func (s *Store) CancelSessionPermissions(ctx context.Context, sessionID string) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	_, err := s.db.ExecContext(ctx,
		`UPDATE permissions SET status = 'cancelled', resolved_at = ? WHERE session_id = ? AND status = 'pending';`,
		now, sessionID,
	)
	return err
}

// CancelAllPendingPermissions cancels leftover pending permissions after daemon restart.
func (s *Store) CancelAllPendingPermissions(ctx context.Context) error {
	now := time.Now().UTC().Format(time.RFC3339Nano)
	_, err := s.db.ExecContext(ctx,
		`UPDATE permissions SET status = 'cancelled', resolved_at = ? WHERE status = 'pending';`,
		now,
	)
	return err
}

// SaveAttachment inserts an attachment metadata record.
func (s *Store) SaveAttachment(ctx context.Context, att Attachment) error {
	if att.CreatedAt.IsZero() {
		att.CreatedAt = time.Now().UTC()
	}
	const q = `
INSERT INTO attachments (attachment_id, session_id, kind, filename, mime_type, size_bytes, disk_path, created_at)
VALUES (?, ?, ?, ?, ?, ?, ?, ?);`
	_, err := s.db.ExecContext(ctx, q,
		att.AttachmentID, att.SessionID, att.Kind, att.Filename, att.MimeType, att.SizeBytes, att.DiskPath,
		att.CreatedAt.UTC().Format(time.RFC3339Nano),
	)
	if err != nil {
		return fmt.Errorf("save attachment %s: %w", att.AttachmentID, err)
	}
	return nil
}

// GetAttachment fetches an attachment by ID.
func (s *Store) GetAttachment(ctx context.Context, attachmentID string) (*Attachment, error) {
	const q = `
SELECT attachment_id, session_id, kind, filename, mime_type, size_bytes, disk_path, created_at
FROM attachments WHERE attachment_id = ?;`
	row := s.db.QueryRowContext(ctx, q, attachmentID)
	att, err := scanAttachment(row)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("get attachment %s: %w", attachmentID, err)
	}
	return &att, nil
}

// ListSessionAttachments returns attachments uploaded for a session.
func (s *Store) ListSessionAttachments(ctx context.Context, sessionID string) ([]Attachment, error) {
	const q = `
SELECT attachment_id, session_id, kind, filename, mime_type, size_bytes, disk_path, created_at
FROM attachments WHERE session_id = ? ORDER BY created_at ASC;`
	rows, err := s.db.QueryContext(ctx, q, sessionID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	out := make([]Attachment, 0)
	for rows.Next() {
		att, err := scanAttachment(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, att)
	}
	return out, rows.Err()
}

type rowScanner interface {
	Scan(dest ...any) error
}

func scanSession(r rowScanner) (Session, error) {
	var (
		sess                   Session
		autoApproveInt         int
		usageJSON              string
		metricsJSON            string
		activityJSON           string
		createdStr, updatedStr string
	)
	if err := r.Scan(
		&sess.SessionID, &sess.ProjectID, &sess.Cwd, &sess.Pool, &sess.Title,
		&sess.Status, &sess.Model, &sess.ThinkingLevel, &sess.Mode, &autoApproveInt,
		&sess.ParentSessionID, &sess.BranchFromSeq, &sess.BranchLabel, &sess.ACPSessionID, &sess.ContextSeed,
		&usageJSON, &metricsJSON, &activityJSON, &createdStr, &updatedStr,
		&sess.Pinned, &sess.PinnedAt, &sess.Archived, &sess.ArchivedAt,
	); err != nil {
		return Session{}, err
	}
	sess.AutoApproveAll = autoApproveInt != 0
	if usageJSON != "" {
		var u ContextUsage
		if err := json.Unmarshal([]byte(usageJSON), &u); err == nil {
			NormalizeContextUsage(&u)
			sess.ContextUsage = &u
		}
	}
	if metricsJSON != "" {
		var m SessionMetrics
		if err := json.Unmarshal([]byte(metricsJSON), &m); err == nil {
			sess.Metrics = &m
		}
	}
	if activityJSON != "" {
		sess.AgentActivityJSON = activityJSON
		populateActivitySummary(&sess, activityJSON)
	}
	sess.CreatedAt = parseTime(createdStr)
	sess.UpdatedAt = parseTime(updatedStr)
	return sess, nil
}

func populateActivitySummary(sess *Session, activityJSON string) {
	act := agentviz.UnmarshalActivity(activityJSON)
	if sess.Status != StatusRunning && sess.Status != StatusWaitingPermission {
		agentviz.ReconcileIdle(act, time.Time{})
	}
	sum := agentviz.Summary(act)
	sess.SubagentCount = sum.SubagentCount
	sess.RunningSubagentCount = sum.RunningSubagentCount
	sess.HasSwarm = sum.HasSwarm
	sess.SwarmWorkingCount = sum.SwarmWorkingCount
	sess.SwarmMemberCount = sum.SwarmMemberCount
}

func scanEvents(rows *sql.Rows) ([]Event, error) {
	out := make([]Event, 0)
	for rows.Next() {
		var (
			ev         Event
			payloadStr string
		)
		if err := rows.Scan(&ev.Seq, &ev.SessionID, &ev.Type, &payloadStr, &ev.Ts); err != nil {
			return nil, err
		}
		ev.Payload = json.RawMessage(payloadStr)
		out = append(out, ev)
	}
	return out, rows.Err()
}

func scanPermission(r rowScanner) (PermissionRecord, error) {
	var (
		rec         PermissionRecord
		payloadStr  string
		createdStr  string
		resolvedStr sql.NullString
	)
	if err := r.Scan(
		&rec.ReqID, &rec.SessionID, &rec.RPCID, &rec.RiskLevel, &rec.Summary,
		&payloadStr, &rec.Status, &rec.Decision, &createdStr, &resolvedStr,
	); err != nil {
		return PermissionRecord{}, err
	}
	rec.PayloadJSON = json.RawMessage(payloadStr)
	rec.CreatedAt = parseTime(createdStr)
	if resolvedStr.Valid && resolvedStr.String != "" {
		t := parseTime(resolvedStr.String)
		rec.ResolvedAt = &t
	}
	return rec, nil
}

func scanAttachment(r rowScanner) (Attachment, error) {
	var (
		att        Attachment
		createdStr string
	)
	if err := r.Scan(
		&att.AttachmentID, &att.SessionID, &att.Kind, &att.Filename,
		&att.MimeType, &att.SizeBytes, &att.DiskPath, &createdStr,
	); err != nil {
		return Attachment{}, err
	}
	att.CreatedAt = parseTime(createdStr)
	return att, nil
}

// GetRecentModelConfig returns the persisted most recently used model and thinking intensity.
func (s *Store) GetRecentModelConfig(ctx context.Context) (RecentModelConfig, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT key, value FROM bridge_preferences WHERE key IN (?, ?);`,
		prefRecentModel, prefRecentThinkingLevel,
	)
	if err != nil {
		return RecentModelConfig{}, fmt.Errorf("get recent model config: %w", err)
	}
	defer rows.Close()

	var cfg RecentModelConfig
	for rows.Next() {
		var k, v string
		if err := rows.Scan(&k, &v); err != nil {
			return RecentModelConfig{}, fmt.Errorf("scan recent model config: %w", err)
		}
		v = strings.TrimSpace(v)
		switch k {
		case prefRecentModel:
			cfg.Model = v
		case prefRecentThinkingLevel:
			cfg.ThinkingLevel = v
		}
	}
	return cfg, rows.Err()
}

// SaveRecentModelConfig persists non-empty model and/or thinking_level preferences.
// Passing an empty string for either field leaves its stored value unchanged.
func (s *Store) SaveRecentModelConfig(ctx context.Context, model, thinkingLevel string) error {
	model = strings.TrimSpace(model)
	thinkingLevel = strings.TrimSpace(thinkingLevel)
	if model == "" && thinkingLevel == "" {
		return nil
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return fmt.Errorf("begin save recent model config tx: %w", err)
	}
	defer tx.Rollback()

	now := time.Now().UTC().Format(time.RFC3339Nano)
	const q = `
INSERT INTO bridge_preferences (key, value, updated_at)
VALUES (?, ?, ?)
ON CONFLICT(key) DO UPDATE SET
    value      = excluded.value,
    updated_at = excluded.updated_at;`

	if model != "" {
		if _, err := tx.ExecContext(ctx, q, prefRecentModel, model, now); err != nil {
			return fmt.Errorf("save recent model: %w", err)
		}
	}
	if thinkingLevel != "" {
		if _, err := tx.ExecContext(ctx, q, prefRecentThinkingLevel, thinkingLevel, now); err != nil {
			return fmt.Errorf("save recent thinking_level: %w", err)
		}
	}
	if err := tx.Commit(); err != nil {
		return fmt.Errorf("commit save recent model config tx: %w", err)
	}
	return nil
}

func (s *Store) GetConfigTemplate(ctx context.Context) (*acp.SessionConfigTemplate, error) {
	var value string
	err := s.db.QueryRowContext(ctx,
		`SELECT value FROM bridge_preferences WHERE key = ?;`, prefConfigTemplate,
	).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("get config template: %w", err)
	}
	var tpl acp.SessionConfigTemplate
	if err := json.Unmarshal([]byte(value), &tpl); err != nil {
		return nil, fmt.Errorf("unmarshal config template: %w", err)
	}
	if len(tpl.ConfigOptions) == 0 && len(tpl.Modes) == 0 {
		return nil, nil
	}
	if tpl.ConfigOptions == nil {
		tpl.ConfigOptions = []acp.ConfigOption{}
	}
	if tpl.Modes == nil {
		tpl.Modes = []acp.ModeOption{}
	}
	return &tpl, nil
}

func (s *Store) SaveConfigTemplate(ctx context.Context, tpl *acp.SessionConfigTemplate) error {
	if tpl == nil || (len(tpl.ConfigOptions) == 0 && len(tpl.Modes) == 0) {
		return nil
	}
	value, err := json.Marshal(tpl.Clone())
	if err != nil {
		return fmt.Errorf("marshal config template: %w", err)
	}
	const q = `
INSERT INTO bridge_preferences (key, value, updated_at)
VALUES (?, ?, ?)
ON CONFLICT(key) DO UPDATE SET
    value      = excluded.value,
    updated_at = excluded.updated_at;`
	now := time.Now().UTC().Format(time.RFC3339Nano)
	if _, err := s.db.ExecContext(ctx, q, prefConfigTemplate, string(value), now); err != nil {
		return fmt.Errorf("save config template: %w", err)
	}
	return nil
}

func (s *Store) GetAvailableCommandsTemplate(ctx context.Context) ([]acp.AvailableCommand, error) {
	var value string
	err := s.db.QueryRowContext(ctx,
		`SELECT value FROM bridge_preferences WHERE key = ?;`, prefAvailableCommandsTemplate,
	).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("get available commands template: %w", err)
	}
	var cmds []acp.AvailableCommand
	if err := json.Unmarshal([]byte(value), &cmds); err != nil {
		return nil, fmt.Errorf("unmarshal available commands template: %w", err)
	}
	normalized := acp.NormalizeAvailableCommands(cmds)
	if len(normalized) == 0 {
		return nil, nil
	}
	return normalized, nil
}

func (s *Store) SaveAvailableCommandsTemplate(ctx context.Context, cmds []acp.AvailableCommand) error {
	normalized := acp.NormalizeAvailableCommands(cmds)
	if len(normalized) == 0 {
		return nil
	}
	value, err := json.Marshal(normalized)
	if err != nil {
		return fmt.Errorf("marshal available commands template: %w", err)
	}
	const q = `
INSERT INTO bridge_preferences (key, value, updated_at)
VALUES (?, ?, ?)
ON CONFLICT(key) DO UPDATE SET
    value      = excluded.value,
    updated_at = excluded.updated_at;`
	now := time.Now().UTC().Format(time.RFC3339Nano)
	if _, err := s.db.ExecContext(ctx, q, prefAvailableCommandsTemplate, string(value), now); err != nil {
		return fmt.Errorf("save available commands template: %w", err)
	}
	return nil
}

func parseTime(s string) time.Time {
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339, "2006-01-02 15:04:05"} {
		if t, err := time.Parse(layout, s); err == nil {
			return t.UTC()
		}
	}
	return time.Time{}
}
