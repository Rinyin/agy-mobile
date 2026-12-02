package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"maps"
	"time"
)

type contextExecer interface {
	ExecContext(context.Context, string, ...any) (sql.Result, error)
}

func recordRetiredACPSession(ctx context.Context, qer contextExecer, acpID string) error {
	if acpID == "" {
		return nil
	}
	_, err := qer.ExecContext(ctx, `INSERT OR IGNORE INTO retired_acp_sessions (session_id) VALUES (?);`, acpID)
	return err
}

// CompleteTurnWithEvent commits a turn's metrics alongside the event that supplies them in replay.
func (s *Store) CompleteTurnWithEvent(ctx context.Context, sessionID string, tm TurnMetrics, payload map[string]any) (Event, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Event{}, err
	}
	defer tx.Rollback()
	metrics, err := recordSessionTurnMetrics(ctx, tx, sessionID, tm)
	if err != nil {
		return Event{}, err
	}
	completed := make(map[string]any, len(payload)+1)
	maps.Copy(completed, payload)
	completed["session_metrics"] = metrics
	ev, err := appendEvent(ctx, tx, sessionID, "turn.completed", completed)
	if err != nil {
		return Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return Event{}, fmt.Errorf("commit turn completion: %w", err)
	}
	return ev, nil
}

func (s *Store) ListRetiredACPSessions(ctx context.Context) ([]string, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT session_id FROM retired_acp_sessions;`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}

// RewindSession commits the backing change, transcript truncation, and replay event together.
func (s *Store) RewindSession(ctx context.Context, targetSeq int64, previousACPID, restoredText string, session Session) (Event, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Event{}, err
	}
	defer tx.Rollback()

	var targetFound bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM events WHERE seq = ? AND session_id = ?);`, targetSeq, session.SessionID).Scan(&targetFound); err != nil {
		return Event{}, err
	}
	if !targetFound {
		return Event{}, ErrNotFound
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM events WHERE session_id = ? AND seq >= ?;`, session.SessionID, targetSeq); err != nil {
		return Event{}, err
	}
	var metricsJSON string
	if session.Metrics != nil {
		b, err := json.Marshal(session.Metrics)
		if err != nil {
			return Event{}, err
		}
		metricsJSON = string(b)
	}
	res, err := tx.ExecContext(ctx, `UPDATE sessions SET acp_session_id = ?, context_seed = ?, model = ?,
		thinking_level = ?, mode = ?, status = ?, agent_activity_json = ?, context_usage_json = '', metrics_json = ?, updated_at = ?
		WHERE session_id = ?;`, session.ACPSessionID, session.ContextSeed, session.Model, session.ThinkingLevel,
		session.Mode, StatusIdle, session.AgentActivityJSON, metricsJSON, time.Now().UTC().Format(time.RFC3339Nano), session.SessionID)
	if err != nil {
		return Event{}, err
	}
	if count, err := res.RowsAffected(); err != nil {
		return Event{}, err
	} else if count == 0 {
		return Event{}, ErrNotFound
	}
	if previousACPID != session.ACPSessionID {
		if err := recordRetiredACPSession(ctx, tx, previousACPID); err != nil {
			return Event{}, err
		}
	}
	ev, err := appendEvent(ctx, tx, session.SessionID, "session.rewound", map[string]any{
		"session_id": session.SessionID, "target_seq": targetSeq, "restored_text": restoredText,
		"session_metrics": session.Metrics, "usage": nil,
	})
	if err != nil {
		return Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return Event{}, fmt.Errorf("commit session rewind: %w", err)
	}
	return ev, nil
}

// CreateSessionBranch copies a fixed transcript and publishes the new session in one transaction.
func (s *Store) CreateSessionBranch(ctx context.Context, session Session, prefix []Event) (Event, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Event{}, err
	}
	defer tx.Rollback()
	if err := upsertSession(ctx, tx, session); err != nil {
		return Event{}, err
	}
	if _, _, err := copySessionEvents(ctx, tx, session.SessionID, prefix); err != nil {
		return Event{}, err
	}
	ev, err := appendEvent(ctx, tx, session.SessionID, "session.created", map[string]any{"session": session})
	if err != nil {
		return Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return Event{}, fmt.Errorf("commit session fork: %w", err)
	}
	return ev, nil
}
