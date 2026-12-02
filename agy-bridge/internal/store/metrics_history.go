package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"time"

	"agy-bridge/internal/acp"
)

// SessionMetricsFromEvents rebuilds cumulative metrics from chronological history.
// Historical snapshots in turn completion payloads may belong to a source branch.
func SessionMetricsFromEvents(events []Event) *SessionMetrics {
	var metrics *SessionMetrics
	var startedAt time.Time
	for _, event := range events {
		switch event.Type {
		case "turn.started":
			if startedAt.IsZero() {
				startedAt, _ = time.Parse(time.RFC3339Nano, event.Ts)
			}
		case "turn.completed":
			completedAt, _ := time.Parse(time.RFC3339Nano, event.Ts)
			var durationMs int64
			if !startedAt.IsZero() && completedAt.After(startedAt) {
				durationMs = max(1, completedAt.Sub(startedAt).Milliseconds())
			}
			startedAt = time.Time{}
			var payload struct {
				Metrics *TurnMetrics     `json:"turn_metrics"`
				Usage   *acp.PromptUsage `json:"usage"`
			}
			if json.Unmarshal(event.Payload, &payload) != nil {
				continue
			}
			if payload.Metrics == nil {
				estimated := ComputeTurnMetricsWithGeneration(payload.Usage, durationMs, 0, 0)
				payload.Metrics = &estimated
			}
			next := AccumulateSessionMetrics(metrics, *payload.Metrics)
			metrics = &next
		case "turn.failed":
			startedAt = time.Time{}
		}
	}
	return metrics
}

func readSessionMetricEvents(ctx context.Context, tx *sql.Tx, sessionID string) ([]Event, error) {
	rows, err := tx.QueryContext(ctx,
		`SELECT seq, session_id, type, payload_json, created_at FROM events
		WHERE session_id = ? AND type IN ('turn.started', 'turn.completed', 'turn.failed') ORDER BY seq ASC;`,
		sessionID,
	)
	if err != nil {
		return nil, fmt.Errorf("read session metric events: %w", err)
	}
	defer rows.Close()
	return scanEvents(rows)
}
