package store

import (
	"context"
	"encoding/json"
	"testing"
)

func TestCompleteTurnCommitsMetricsWithReplayEvent(t *testing.T) {
	st, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	ctx := context.Background()
	const id = "metrics-session"
	if err := st.UpsertSession(ctx, Session{SessionID: id}); err != nil {
		t.Fatal(err)
	}
	tm := TurnMetrics{DurationMs: 1000, OutputTokens: 20, TotalTokens: 20}
	if _, err := st.CompleteTurnWithEvent(ctx, id, tm, map[string]any{"unserializable": make(chan struct{})}); err == nil {
		t.Fatal("turn completion unexpectedly succeeded with an unserializable event")
	}
	session, err := st.GetSession(ctx, id)
	if err != nil || session.Metrics != nil {
		t.Fatalf("failed replay append changed stored metrics: session=%+v, err=%v", session, err)
	}
	events, err := st.ListSessionEventsAll(ctx, id)
	if err != nil || len(events) != 0 {
		t.Fatalf("failed append left replay events: %+v (%v)", events, err)
	}
	ev, err := st.CompleteTurnWithEvent(ctx, id, tm, map[string]any{"turn_metrics": tm})
	if err != nil {
		t.Fatal(err)
	}
	var payload struct {
		Metrics *SessionMetrics `json:"session_metrics"`
	}
	if err := json.Unmarshal(ev.Payload, &payload); err != nil || payload.Metrics == nil || payload.Metrics.TurnCount != 1 {
		t.Fatalf("completion event has wrong metrics: %s (%v)", ev.Payload, err)
	}
	session, err = st.GetSession(ctx, id)
	if err != nil || session.Metrics == nil || session.Metrics.TurnCount != payload.Metrics.TurnCount {
		t.Fatalf("completed replay event and stored metrics disagree: session=%+v, err=%v", session, err)
	}
}
