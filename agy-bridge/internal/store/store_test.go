package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestStoreSessionsAndEventReplay(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "bridge.db")
	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open error: %v", err)
	}
	defer st.Close()

	err = st.UpsertSession(ctx, Session{
		SessionID: "sess_1",
		ProjectID: "proj_1",
		Cwd:       "/tmp/proj1",
		Pool:      PoolStandard,
		Title:     "First",
		Status:    StatusRunning,
		Model:     "gemini-2.5-pro",
	})
	if err != nil {
		t.Fatalf("UpsertSession error: %v", err)
	}

	got, err := st.GetSession(ctx, "sess_1")
	if err != nil || got.Title != "First" || got.Status != StatusRunning {
		t.Fatalf("GetSession mismatch: %+v, err=%v", got, err)
	}

	// Append monotonic events across two sessions.
	ev1, err := st.AppendEvent(ctx, "sess_1", "turn.started", map[string]any{"turn_id": "t1"})
	if err != nil {
		t.Fatal(err)
	}
	ev2, err := st.AppendEvent(ctx, "sess_2", "turn.started", map[string]any{"turn_id": "t2"})
	if err != nil {
		t.Fatal(err)
	}
	ev3, err := st.AppendEvent(ctx, "sess_1", "session.update", map[string]any{"kind": "message_chunk", "text": "hello"})
	if err != nil {
		t.Fatal(err)
	}
	if !(ev1.Seq < ev2.Seq && ev2.Seq < ev3.Seq) {
		t.Fatalf("expected strictly increasing seqs, got %d, %d, %d", ev1.Seq, ev2.Seq, ev3.Seq)
	}

	// Global replay after ev1.Seq -> ev2, ev3
	replayed, err := st.ListEventsAfter(ctx, ev1.Seq, 10)
	if err != nil {
		t.Fatal(err)
	}
	if len(replayed) != 2 || replayed[0].Seq != ev2.Seq || replayed[1].Seq != ev3.Seq {
		t.Fatalf("unexpected global replay: %+v", replayed)
	}

	// Session replay after ev1.Seq -> ev3 only
	sessEvents, err := st.ListSessionEvents(ctx, "sess_1", ev1.Seq, 10)
	if err != nil {
		t.Fatal(err)
	}
	if len(sessEvents) != 1 || sessEvents[0].Seq != ev3.Seq {
		t.Fatalf("unexpected session replay: %+v", sessEvents)
	}

	latest, err := st.LatestSeq(ctx)
	if err != nil || latest != ev3.Seq {
		t.Fatalf("LatestSeq expected %d, got %d (err=%v)", ev3.Seq, latest, err)
	}
}

func TestCompactSessionChunksAndPrune(t *testing.T) {
	ctx := context.Background()
	st, err := Open(filepath.Join(t.TempDir(), "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	_, _ = st.AppendEvent(ctx, "s1", "session.update", map[string]any{"kind": "thought_chunk", "text": "Think "})
	_, _ = st.AppendEvent(ctx, "s1", "session.update", map[string]any{"kind": "thought_chunk", "text": "more"})
	_, _ = st.AppendEvent(ctx, "s1", "session.update", map[string]any{"kind": "tool_call", "tool_name": "read_file"})
	_, _ = st.AppendEvent(ctx, "s1", "session.update", map[string]any{"kind": "message_chunk", "text": "Hello "})
	_, _ = st.AppendEvent(ctx, "s1", "session.update", map[string]any{"kind": "message_chunk", "text": "world"})
	lastEv, _ := st.AppendEvent(ctx, "s1", "session.update", map[string]any{"kind": "message_chunk", "text": "!"})

	removed, err := st.CompactSessionChunks(ctx, "s1")
	if err != nil {
		t.Fatalf("CompactSessionChunks error: %v", err)
	}
	if removed != 3 {
		t.Fatalf("expected 3 fragments removed, got %d", removed)
	}

	evs, err := st.ListSessionEvents(ctx, "s1", 0, 100)
	if err != nil {
		t.Fatal(err)
	}
	if len(evs) != 3 {
		t.Fatalf("expected 3 compacted events, got %d", len(evs))
	}
	if evs[2].Seq != lastEv.Seq {
		t.Fatalf("expected last seq %d preserved, got %d", lastEv.Seq, evs[2].Seq)
	}

	var p0, p2 map[string]any
	_ = json.Unmarshal(evs[0].Payload, &p0)
	_ = json.Unmarshal(evs[2].Payload, &p2)
	if p0["text"] != "Think more" {
		t.Fatalf("expected merged thought 'Think more', got %v", p0["text"])
	}
	if p2["text"] != "Hello world!" {
		t.Fatalf("expected merged message 'Hello world!', got %v", p2["text"])
	}

	// Prune down to 2 events.
	pruned, err := st.PruneSessionEvents(ctx, "s1", 2)
	if err != nil {
		t.Fatal(err)
	}
	if pruned != 1 {
		t.Fatalf("expected 1 pruned event, got %d", pruned)
	}
	afterPrune, _ := st.ListSessionEvents(ctx, "s1", 0, 100)
	if len(afterPrune) != 2 || afterPrune[1].Seq != lastEv.Seq {
		t.Fatalf("unexpected events after prune: %+v", afterPrune)
	}
}

func TestCleanupExpiredAttachments(t *testing.T) {
	ctx := context.Background()
	tmp := t.TempDir()
	st, err := Open(filepath.Join(tmp, "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	uploadDir := filepath.Join(tmp, "uploads")
	sessDir := filepath.Join(uploadDir, "s1")
	if err := os.MkdirAll(sessDir, 0700); err != nil {
		t.Fatal(err)
	}

	oldPath := filepath.Join(sessDir, "old.txt")
	newPath := filepath.Join(sessDir, "new.txt")
	_ = os.WriteFile(oldPath, []byte("old"), 0600)
	_ = os.WriteFile(newPath, []byte("new"), 0600)

	_ = st.SaveAttachment(ctx, Attachment{
		AttachmentID: "att_old",
		SessionID:    "s1",
		Kind:         "file",
		Filename:     "old.txt",
		MimeType:     "text/plain",
		SizeBytes:    3,
		DiskPath:     oldPath,
		CreatedAt:    time.Now().UTC().Add(-8 * 24 * time.Hour),
	})
	_ = st.SaveAttachment(ctx, Attachment{
		AttachmentID: "att_new",
		SessionID:    "s1",
		Kind:         "file",
		Filename:     "new.txt",
		MimeType:     "text/plain",
		SizeBytes:    3,
		DiskPath:     newPath,
		CreatedAt:    time.Now().UTC().Add(-1 * time.Hour),
	})

	removed, err := st.CleanupExpiredAttachments(ctx, 7*24*time.Hour, uploadDir)
	if err != nil {
		t.Fatalf("CleanupExpiredAttachments error: %v", err)
	}
	if removed != 1 {
		t.Fatalf("expected 1 expired attachment removed, got %d", removed)
	}
	if _, err := os.Stat(oldPath); !os.IsNotExist(err) {
		t.Fatalf("expected oldPath removed from disk")
	}
	if _, err := os.Stat(newPath); err != nil {
		t.Fatalf("expected newPath preserved on disk: %v", err)
	}
	if _, err := st.GetAttachment(ctx, "att_old"); err != ErrNotFound {
		t.Fatalf("expected att_old deleted from DB, got %v", err)
	}
	if _, err := st.GetAttachment(ctx, "att_new"); err != nil {
		t.Fatalf("expected att_new still in DB, got %v", err)
	}
}

func TestLegacyMigrationAndContextUsageMerge(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "legacy.db")

	// Simulate an existing v1 bridge.db created before context_usage_json existed.
	rawDB, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatal(err)
	}
	legacySchema := `
CREATE TABLE sessions (
    session_id      TEXT PRIMARY KEY,
    project_id      TEXT NOT NULL,
    cwd             TEXT NOT NULL,
    pool            TEXT NOT NULL DEFAULT 'standard',
    title           TEXT NOT NULL DEFAULT '',
    status          TEXT NOT NULL DEFAULT 'idle',
    model           TEXT DEFAULT '',
    thinking_level  TEXT DEFAULT '',
    mode            TEXT DEFAULT '',
    created_at      DATETIME NOT NULL,
    updated_at      DATETIME NOT NULL
);
INSERT INTO sessions (session_id, project_id, cwd, pool, title, status, created_at, updated_at)
VALUES ('legacy-1', 'p1', '/tmp/p1', 'standard', 'Legacy Session', 'idle', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z');
`
	if _, err := rawDB.Exec(legacySchema); err != nil {
		t.Fatalf("seed legacy db: %v", err)
	}
	_ = rawDB.Close()

	// Opening via store.Open MUST idempotently migrate and preserve legacy rows.
	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open migrated db error: %v", err)
	}
	defer st.Close()

	legacySess, err := st.GetSession(ctx, "legacy-1")
	if err != nil {
		t.Fatalf("GetSession legacy-1 error: %v", err)
	}
	if legacySess.Title != "Legacy Session" || legacySess.ContextUsage != nil {
		t.Fatalf("unexpected migrated session: %+v", legacySess)
	}

	// 1. Apply usage_update (used_tokens + context_window_size).
	u1, err := st.UpdateSessionContextUsage(ctx, "legacy-1", ContextUsage{
		UsedTokens:        11283,
		ContextWindowSize: 1048576,
	})
	if err != nil {
		t.Fatalf("UpdateSessionContextUsage window error: %v", err)
	}
	if u1.UsedTokens != 11283 || u1.ContextWindowSize != 1048576 || u1.UsagePercent != 1.08 || u1.UpdatedAt == "" {
		t.Fatalf("unexpected u1: %+v", u1)
	}

	// 2. Merge prompt token breakdown while preserving context_window_size & used_tokens.
	u2, err := st.UpdateSessionContextUsage(ctx, "legacy-1", ContextUsage{
		InputTokens:       11250,
		OutputTokens:      33,
		CachedReadTokens:  500,
		CachedWriteTokens: 100,
		ThoughtTokens:     31,
		TotalTokens:       11283,
	})
	if err != nil {
		t.Fatalf("UpdateSessionContextUsage breakdown error: %v", err)
	}
	if u2.ContextWindowSize != 1048576 || u2.UsagePercent != 1.08 || u2.InputTokens != 11250 || u2.OutputTokens != 33 || u2.CachedReadTokens != 500 || u2.ThoughtTokens != 31 {
		t.Fatalf("unexpected merged u2: %+v", u2)
	}

	// 3. Re-read session via GetSession & ListSessions and confirm context_usage persists cleanly.
	got, err := st.GetSession(ctx, "legacy-1")
	if err != nil || got.ContextUsage == nil {
		t.Fatalf("expected persisted ContextUsage, got %+v err=%v", got, err)
	}
	if got.ContextUsage.UsedTokens != 11283 || got.ContextUsage.ThoughtTokens != 31 {
		t.Fatalf("persisted ContextUsage mismatch: %+v", got.ContextUsage)
	}

	// 4. Verify breakdown-first fallback sets used_tokens from total_tokens when used_tokens == 0.
	_ = st.UpsertSession(ctx, Session{SessionID: "fresh-2", ProjectID: "p1", Cwd: "/tmp/p1"})
	u3, err := st.UpdateSessionContextUsage(ctx, "fresh-2", ContextUsage{
		InputTokens: 900,
		OutputTokens: 100,
		TotalTokens: 1000,
	})
	if err != nil {
		t.Fatal(err)
	}
	if u3.UsedTokens != 1000 || u3.UsagePercent != 0 {
		t.Fatalf("expected used_tokens=1000 and usage_percent=0 with unknown window, got %+v", u3)
	}

	// 5. Re-opening already-migrated DB must stay idempotent.
	_ = st.Close()
	st2, err := Open(dbPath)
	if err != nil {
		t.Fatalf("re-open migrated db failed: %v", err)
	}
	defer st2.Close()
}

func TestListSessionsProjectlessFilterAndUserChunkCompaction(t *testing.T) {
	ctx := context.Background()
	st, err := Open(filepath.Join(t.TempDir(), "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	_ = st.UpsertSession(ctx, Session{SessionID: "s-proj", ProjectID: "demo", Cwd: "/tmp/demo"})
	_ = st.UpsertSession(ctx, Session{SessionID: "s-cli", ProjectID: "", Cwd: "/tmp/workspace"})

	all, err := st.ListSessions(ctx, "")
	if err != nil || len(all) != 2 {
		t.Fatalf("expected 2 total sessions, got %d err=%v", len(all), err)
	}

	for _, sentinel := range []string{"_none", "__none__"} {
		cliOnly, err := st.ListSessions(ctx, sentinel)
		if err != nil || len(cliOnly) != 1 || cliOnly[0].SessionID != "s-cli" {
			t.Fatalf("filter %q expected [s-cli], got %+v err=%v", sentinel, cliOnly, err)
		}
	}

	projOnly, err := st.ListSessions(ctx, "demo")
	if err != nil || len(projOnly) != 1 || projOnly[0].SessionID != "s-proj" {
		t.Fatalf("filter demo expected [s-proj], got %+v err=%v", projOnly, err)
	}

	// Verify consecutive user_message_chunk runs compact cleanly.
	_, _ = st.AppendEvent(ctx, "s-cli", "session.update", map[string]any{"kind": "user_message_chunk", "text": "Hello "})
	_, _ = st.AppendEvent(ctx, "s-cli", "session.update", map[string]any{"kind": "user_message_chunk", "text": "CLI"})
	removed, err := st.CompactSessionChunks(ctx, "s-cli")
	if err != nil || removed != 1 {
		t.Fatalf("expected 1 compacted user_message_chunk, removed=%d err=%v", removed, err)
	}
	evs, _ := st.ListSessionEvents(ctx, "s-cli", 0, 10)
	if len(evs) != 1 {
		t.Fatalf("expected 1 event after compaction, got %d", len(evs))
	}
	var p map[string]any
	_ = json.Unmarshal(evs[0].Payload, &p)
	if p["kind"] != "user_message_chunk" || p["text"] != "Hello CLI" {
		t.Fatalf("unexpected compacted user_message_chunk: %+v", p)
	}
}
