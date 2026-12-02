package store

import (
	"context"
	"database/sql"
	"path/filepath"
	"testing"
	"time"
)

func TestStage2SessionMigrationBindingAndEventOps(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "legacy-stage2.db")

	// Seed a legacy DB missing Stage 1 & Stage 2 columns on sessions.
	rawDB, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatal(err)
	}
	_, err = rawDB.Exec(`
CREATE TABLE sessions (
    session_id     TEXT PRIMARY KEY,
    project_id     TEXT NOT NULL,
    cwd            TEXT NOT NULL,
    pool           TEXT NOT NULL DEFAULT 'standard',
    title          TEXT NOT NULL DEFAULT '',
    status         TEXT NOT NULL DEFAULT 'idle',
    model          TEXT DEFAULT '',
    thinking_level TEXT DEFAULT '',
    mode           TEXT DEFAULT '',
    created_at     DATETIME NOT NULL,
    updated_at     DATETIME NOT NULL
);
INSERT INTO sessions (session_id, project_id, cwd, pool, title, status, created_at, updated_at)
VALUES ('root-1', 'demo', '/tmp/demo', 'standard', 'Root Session', 'idle', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z');
`)
	if err != nil {
		t.Fatal(err)
	}
	_ = rawDB.Close()

	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open legacy db with Stage 2 migrations failed: %v", err)
	}
	defer st.Close()

	// Verify ACP binding + context seed persistence & clear.
	if err := st.UpdateSessionACPBinding(ctx, "root-1", "acp-backing-2", "prior transcript seed"); err != nil {
		t.Fatalf("UpdateSessionACPBinding failed: %v", err)
	}
	got, err := st.GetSession(ctx, "root-1")
	if err != nil {
		t.Fatal(err)
	}
	if got.ACPSessionID != "acp-backing-2" || got.ContextSeed != "prior transcript seed" {
		t.Fatalf("unexpected ACP binding: %+v", got)
	}
	if err := st.ClearSessionContextSeed(ctx, "root-1"); err != nil {
		t.Fatalf("ClearSessionContextSeed failed: %v", err)
	}
	got, _ = st.GetSession(ctx, "root-1")
	if got.ACPSessionID != "acp-backing-2" || got.ContextSeed != "" {
		t.Fatalf("expected context_seed cleared while acp_session_id kept, got %+v", got)
	}

	// Verify event append, LastUserMessage, CopySessionEventsUpToSeq (skipping session.rewound), and DeleteSessionEventsFromSeq.
	ev1, err := st.AppendEvent(ctx, "root-1", "turn.started", map[string]any{"user_message": "First prompt"})
	if err != nil {
		t.Fatal(err)
	}
	ev2, err := st.AppendEvent(ctx, "root-1", "session.update", map[string]any{"kind": "message_chunk", "text": "First reply"})
	if err != nil {
		t.Fatal(err)
	}
	_, err = st.AppendEvent(ctx, "root-1", "session.rewound", map[string]any{"target_seq": ev2.Seq})
	if err != nil {
		t.Fatal(err)
	}
	ev4, err := st.AppendEvent(ctx, "root-1", "turn.started", map[string]any{"user_message": "Second prompt"})
	if err != nil {
		t.Fatal(err)
	}
	_, err = st.AppendEvent(ctx, "root-1", "session.update", map[string]any{"kind": "message_chunk", "text": "Second reply"})
	if err != nil {
		t.Fatal(err)
	}

	lastMsg, err := st.LastUserMessage(ctx, "root-1")
	if err != nil || lastMsg != "Second prompt" {
		t.Fatalf("expected LastUserMessage='Second prompt', got %q err=%v", lastMsg, err)
	}

	// Fork row with branch metadata.
	now := time.Now().UTC()
	if err := st.UpsertSession(ctx, Session{
		SessionID:       "fork-1",
		ProjectID:       "demo",
		Cwd:             "/tmp/demo",
		Pool:            PoolStandard,
		Title:           "Forked Branch",
		Status:          StatusIdle,
		ParentSessionID: "root-1",
		BranchFromSeq:   ev2.Seq,
		BranchLabel:     "Alt",
		ACPSessionID:    "fork-1",
		CreatedAt:       now,
		UpdatedAt:       now,
	}); err != nil {
		t.Fatal(err)
	}

	copied, maxSeq, err := st.CopySessionEventsUpToSeq(ctx, "root-1", "fork-1", ev4.Seq-1)
	if err != nil {
		t.Fatalf("CopySessionEventsUpToSeq failed: %v", err)
	}
	// ev1 and ev2 copied; session.rewound skipped!
	if copied != 2 || maxSeq != ev2.Seq {
		t.Fatalf("expected 2 copied events up to seq %d, got copied=%d maxSeq=%d", ev2.Seq, copied, maxSeq)
	}
	forkEvents, err := st.ListSessionEventsAll(ctx, "fork-1")
	if err != nil || len(forkEvents) != 2 || forkEvents[0].Type != "turn.started" || forkEvents[1].Type != "session.update" {
		t.Fatalf("unexpected forked events: %+v err=%v", forkEvents, err)
	}

	// Delete events >= ev4.Seq from root-1.
	deleted, err := st.DeleteSessionEventsFromSeq(ctx, "root-1", ev4.Seq)
	if err != nil {
		t.Fatal(err)
	}
	if deleted != 2 {
		t.Fatalf("expected 2 deleted events from seq %d, got %d", ev4.Seq, deleted)
	}
	remaining, _ := st.ListSessionEventsAll(ctx, "root-1")
	if len(remaining) != 3 || remaining[0].Seq != ev1.Seq {
		t.Fatalf("unexpected remaining events after delete: %+v", remaining)
	}
	lastAfterDel, _ := st.LastUserMessage(ctx, "root-1")
	if lastAfterDel != "First prompt" {
		t.Fatalf("expected LastUserMessage='First prompt' after delete, got %q", lastAfterDel)
	}
}
