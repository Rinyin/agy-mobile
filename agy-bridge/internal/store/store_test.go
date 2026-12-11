package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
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
	if legacySess.Pinned || legacySess.PinnedAt != "" || legacySess.Archived || legacySess.ArchivedAt != "" {
		t.Fatalf("unexpected migrated metadata: %+v", legacySess)
	}
	if err := st.migrateSessionsContextUsage(ctx); err != nil {
		t.Fatalf("repeat migration: %v", err)
	}
	repeated, err := st.GetSession(ctx, "legacy-1")
	if err != nil || repeated.Title != legacySess.Title || !repeated.UpdatedAt.Equal(legacySess.UpdatedAt) {
		t.Fatalf("repeat migration changed legacy row: %+v err=%v", repeated, err)
	}

	// 1. Apply usage_update (used_tokens + context_window_size).
	u1, err := st.UpdateSessionContextUsage(ctx, "legacy-1", ContextUsage{
		UsedTokens:        11283,
		ContextWindowSize: 1048576,
	})
	if err != nil {
		t.Fatalf("UpdateSessionContextUsage window error: %v", err)
	}
	if u1.UsedTokens != 11283 || u1.ContextWindowSize != EffectiveMaxContextWindow || u1.RawContextWindowSize != 1048576 || u1.UsagePercent != 2.15 || u1.UpdatedAt == "" {
		t.Fatalf("unexpected u1: %+v", u1)
	}

	// 2. Merge prompt token breakdown while preserving capped context_window_size & raw_context_window_size.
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
	if u2.ContextWindowSize != EffectiveMaxContextWindow || u2.RawContextWindowSize != 1048576 || u2.UsagePercent != 2.15 || u2.InputTokens != 11250 || u2.OutputTokens != 33 || u2.CachedReadTokens != 500 || u2.ThoughtTokens != 31 {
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
		InputTokens:  900,
		OutputTokens: 100,
		TotalTokens:  1000,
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
	if reopened, err := st2.GetSession(ctx, "legacy-1"); err != nil || reopened.Title != "Legacy Session" {
		t.Fatalf("reopen lost legacy row: %+v err=%v", reopened, err)
	}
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

func TestContextUsage512KCapAndLegacyReadNormalization(t *testing.T) {
	ctx := context.Background()
	st, err := Open(filepath.Join(t.TempDir(), "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	// 1. 1M (1,048,576) caps cleanly to 512K (524,288) while preserving raw_context_window_size.
	_ = st.UpsertSession(ctx, Session{SessionID: "s-1m", ProjectID: "p1", Cwd: "/tmp/p1"})
	u1m, err := st.UpdateSessionContextUsage(ctx, "s-1m", ContextUsage{
		UsedTokens:        262144,
		ContextWindowSize: 1048576,
	})
	if err != nil {
		t.Fatal(err)
	}
	if u1m.ContextWindowSize != EffectiveMaxContextWindow || u1m.RawContextWindowSize != 1048576 || u1m.UsagePercent != 50.0 {
		t.Fatalf("expected 512K cap with 50%% usage, got %+v", u1m)
	}

	// 2. Smaller window (< 512K, e.g., 200,000) remains untouched without raw_context_window_size.
	_ = st.UpsertSession(ctx, Session{SessionID: "s-200k", ProjectID: "p1", Cwd: "/tmp/p1"})
	u200k, err := st.UpdateSessionContextUsage(ctx, "s-200k", ContextUsage{
		UsedTokens:        50000,
		ContextWindowSize: 200000,
	})
	if err != nil {
		t.Fatal(err)
	}
	if u200k.ContextWindowSize != 200000 || u200k.RawContextWindowSize != 0 || u200k.UsagePercent != 25.0 {
		t.Fatalf("expected 200K window untouched, got %+v", u200k)
	}

	// 3. Over-512K usage clamps cleanly to 100%.
	uOver, err := st.UpdateSessionContextUsage(ctx, "s-1m", ContextUsage{
		UsedTokens:        600000,
		ContextWindowSize: 1048576,
	})
	if err != nil {
		t.Fatal(err)
	}
	if uOver.ContextWindowSize != EffectiveMaxContextWindow || uOver.UsagePercent != 100.0 {
		t.Fatalf("expected over-512K usage clamped to 100%%, got %+v", uOver)
	}

	// 4. Legacy DB row stored directly with 1048576 must auto-normalize on GetSession & ListSessions!
	_ = st.UpsertSession(ctx, Session{SessionID: "s-legacy-1m", ProjectID: "p1", Cwd: "/tmp/p1"})
	legacyJSON := `{"used_tokens":362331,"context_window_size":1048576,"usage_percent":34.55}`
	if _, err := st.db.ExecContext(ctx, `UPDATE sessions SET context_usage_json = ? WHERE session_id = ?;`, legacyJSON, "s-legacy-1m"); err != nil {
		t.Fatal(err)
	}
	got, err := st.GetSession(ctx, "s-legacy-1m")
	if err != nil || got.ContextUsage == nil {
		t.Fatalf("GetSession legacy row failed: %+v err=%v", got, err)
	}
	if got.ContextUsage.ContextWindowSize != EffectiveMaxContextWindow || got.ContextUsage.RawContextWindowSize != 1048576 || got.ContextUsage.UsagePercent != 69.11 {
		t.Fatalf("expected legacy 1M row normalized to 512K (69.11%%), got %+v", got.ContextUsage)
	}
}

func TestResetStaleRunningSessionsReconcilesSwarmActivity(t *testing.T) {
	ctx := context.Background()
	st, err := Open(filepath.Join(t.TempDir(), "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()

	staleAct := `{"subagents":[{"id":"sub-1","role":"reviewer","status":"running"},{"id":"sub-2","role":"linter","status":"failed"}],"swarm":{"active":true,"title":"Old Swarm","members":[{"name":"monitor","state":"working"},{"name":"worker-1","state":"killed"},{"name":"worker-2","state":"stopped"}],"threads":[],"messages":[],"board_head":5}}`

	// 1. Stale running session (left from daemon crash) with working swarm + running subagent.
	if err := st.UpsertSession(ctx, Session{
		SessionID:         "s-stale-running",
		ProjectID:         "p1",
		Cwd:               "/tmp/p1",
		Status:            StatusRunning,
		AgentActivityJSON: staleAct,
	}); err != nil {
		t.Fatal(err)
	}

	// 2. Already-idle session with zombie working monitor (mirrors real historical session/load row).
	if err := st.UpsertSession(ctx, Session{
		SessionID:         "s-idle-zombie",
		ProjectID:         "p1",
		Cwd:               "/tmp/p1",
		Status:            StatusIdle,
		AgentActivityJSON: staleAct,
	}); err != nil {
		t.Fatal(err)
	}

	// Even BEFORE ResetStaleRunningSessions, reading an idle session must report 0 working / 0 running.
	preIdle, err := st.GetSession(ctx, "s-idle-zombie")
	if err != nil {
		t.Fatal(err)
	}
	if preIdle.SwarmWorkingCount != 0 || preIdle.RunningSubagentCount != 0 || !preIdle.HasSwarm || preIdle.SwarmMemberCount != 2 {
		t.Fatalf("expected idle session read to reconcile summary counters, got %+v", preIdle)
	}

	// Startup reset must reset status->idle AND persist reconciled agent_activity_json for BOTH sessions.
	if err := st.ResetStaleRunningSessions(ctx); err != nil {
		t.Fatalf("ResetStaleRunningSessions failed: %v", err)
	}

	for _, sid := range []string{"s-stale-running", "s-idle-zombie"} {
		sess, err := st.GetSession(ctx, sid)
		if err != nil {
			t.Fatalf("GetSession(%s): %v", sid, err)
		}
		if sess.Status != StatusIdle {
			t.Fatalf("%s: expected status=idle, got %q", sid, sess.Status)
		}
		if sess.SwarmWorkingCount != 0 || sess.RunningSubagentCount != 0 {
			t.Fatalf("%s: expected 0 working/running counts, got %+v", sid, sess)
		}
		var act struct {
			Subagents []struct {
				ID     string `json:"id"`
				Status string `json:"status"`
			} `json:"subagents"`
			Swarm *struct {
				Active  bool `json:"active"`
				Members []struct {
					Name  string `json:"name"`
					State string `json:"state"`
				} `json:"members"`
			} `json:"swarm"`
		}
		if err := json.Unmarshal([]byte(sess.AgentActivityJSON), &act); err != nil {
			t.Fatalf("%s: unmarshal persisted activity: %v", sid, err)
		}
		if act.Swarm == nil || act.Swarm.Active {
			t.Fatalf("%s: expected swarm.active=false after reset, got %+v", sid, act.Swarm)
		}
		if act.Swarm.Members[0].State != "waiting" || act.Swarm.Members[1].State != "killed" || act.Swarm.Members[2].State != "stopped" {
			t.Fatalf("%s: unexpected member states after reset: %+v", sid, act.Swarm.Members)
		}
		if act.Subagents[0].Status != "completed" || act.Subagents[1].Status != "failed" {
			t.Fatalf("%s: unexpected subagent states after reset: %+v", sid, act.Subagents)
		}
	}
}

func TestRecentModelConfigPersistenceAndLegacyUpgrade(t *testing.T) {
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "legacy-bridge.db")

	// 1. Seed a legacy SQLite DB without the bridge_preferences table to verify safe migration.
	rawDB, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatalf("open raw sqlite: %v", err)
	}
	_, err = rawDB.Exec(`
CREATE TABLE sessions (
    session_id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL,
    cwd TEXT NOT NULL,
    pool TEXT NOT NULL DEFAULT 'standard',
    title TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'idle',
    model TEXT DEFAULT '',
    thinking_level TEXT DEFAULT '',
    mode TEXT DEFAULT '',
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL
);
INSERT INTO sessions (session_id, project_id, cwd, title, created_at, updated_at)
VALUES ('legacy-1', 'p1', '/tmp/p1', 'Existing', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z');
`)
	if err != nil {
		_ = rawDB.Close()
		t.Fatalf("seed legacy schema: %v", err)
	}
	_ = rawDB.Close()

	// 2. Open with Store — must preserve existing rows and create bridge_preferences idempotently.
	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open legacy db: %v", err)
	}
	sess, err := st.GetSession(ctx, "legacy-1")
	if err != nil || sess.Title != "Existing" {
		_ = st.Close()
		t.Fatalf("expected legacy session preserved, got %+v err=%v", sess, err)
	}

	got, err := st.GetRecentModelConfig(ctx)
	if err != nil {
		_ = st.Close()
		t.Fatalf("GetRecentModelConfig initial: %v", err)
	}
	if got.Model != "" || got.ThinkingLevel != "" {
		_ = st.Close()
		t.Fatalf("expected empty initial recent config, got %+v", got)
	}

	// 3. Save model only, then thinking only (must preserve model).
	if err := st.SaveRecentModelConfig(ctx, "claude-opus-5-5", ""); err != nil {
		_ = st.Close()
		t.Fatalf("SaveRecentModelConfig model: %v", err)
	}
	got, err = st.GetRecentModelConfig(ctx)
	if err != nil || got.Model != "claude-opus-5-5" || got.ThinkingLevel != "" {
		_ = st.Close()
		t.Fatalf("unexpected after model save: %+v err=%v", got, err)
	}

	if err := st.SaveRecentModelConfig(ctx, "", "low"); err != nil {
		_ = st.Close()
		t.Fatalf("SaveRecentModelConfig thinking: %v", err)
	}
	_ = st.Close()

	// 4. Re-open DB and confirm persistence across daemon restarts.
	st2, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Re-open db: %v", err)
	}
	defer st2.Close()

	got2, err := st2.GetRecentModelConfig(ctx)
	if err != nil {
		t.Fatalf("GetRecentModelConfig after reopen: %v", err)
	}
	if got2.Model != "claude-opus-5-5" || got2.ThinkingLevel != "low" {
		t.Fatalf("expected claude-opus-5-5 / low after reopen, got %+v", got2)
	}

	// Updating model leaves thinking_level intact.
	if err := st2.SaveRecentModelConfig(ctx, "gemini-4-neon", ""); err != nil {
		t.Fatalf("SaveRecentModelConfig model update: %v", err)
	}
	got3, err := st2.GetRecentModelConfig(ctx)
	if err != nil || got3.Model != "gemini-4-neon" || got3.ThinkingLevel != "low" {
		t.Fatalf("expected gemini-4-neon / low, got %+v err=%v", got3, err)
	}
}

func TestUpdateSessionMeta(t *testing.T) {
	ctx := context.Background()
	st, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	originalTime := time.Now().UTC().Add(-time.Hour)
	if err := st.UpsertSession(ctx, Session{SessionID: "s1", Title: "Original", CreatedAt: originalTime, UpdatedAt: originalTime}); err != nil {
		t.Fatal(err)
	}
	update := func(patch SessionMetaPatch) *Session {
		t.Helper()
		sess, err := st.UpdateSessionMeta(ctx, "s1", patch)
		if err != nil {
			t.Fatal(err)
		}
		return sess
	}
	enabled, disabled := true, false

	pinned := update(SessionMetaPatch{Pinned: &enabled})
	if !pinned.Pinned || pinned.PinnedAt == "" || !pinned.UpdatedAt.Equal(originalTime) || !pinned.CreatedAt.Equal(originalTime) {
		t.Fatalf("pin changed activity timestamp or was not saved: %+v", pinned)
	}
	archived := update(SessionMetaPatch{Archived: &enabled})
	if !archived.Archived || archived.ArchivedAt == "" || archived.PinnedAt != pinned.PinnedAt || !archived.UpdatedAt.Equal(originalTime) {
		t.Fatalf("archive changed existing metadata or activity timestamp: %+v", archived)
	}
	for _, value := range []string{archived.PinnedAt, archived.ArchivedAt} {
		stamp, err := time.Parse(time.RFC3339Nano, value)
		if err != nil || stamp.Location() != time.UTC {
			t.Fatalf("metadata timestamp must be UTC RFC3339Nano: %q err=%v", value, err)
		}
	}
	unchangedTitle := "  Original \n"
	repeated := update(SessionMetaPatch{Title: &unchangedTitle, Pinned: &enabled, Archived: &enabled})
	if repeated.Title != "Original" || repeated.PinnedAt != archived.PinnedAt || repeated.ArchivedAt != archived.ArchivedAt || !repeated.UpdatedAt.Equal(originalTime) {
		t.Fatalf("repeated metadata update changed timestamps: %+v", repeated)
	}
	renamedTitle := "  User title \n"
	renamed := update(SessionMetaPatch{Title: &renamedTitle})
	if renamed.Title != "User title" || !renamed.UpdatedAt.After(originalTime) || renamed.PinnedAt != archived.PinnedAt || renamed.ArchivedAt != archived.ArchivedAt {
		t.Fatalf("rename did not preserve pin/archive metadata: %+v", renamed)
	}
	cleared := update(SessionMetaPatch{Pinned: &disabled, Archived: &disabled})
	if cleared.Pinned || cleared.PinnedAt != "" || cleared.Archived || cleared.ArchivedAt != "" || !cleared.UpdatedAt.Equal(renamed.UpdatedAt) {
		t.Fatalf("unpin/unarchive did not clear metadata cleanly: %+v", cleared)
	}
	for deadline := time.Now().Add(100 * time.Millisecond); time.Now().Before(deadline); {
		now := time.Now().UTC().Format(time.RFC3339Nano)
		if now != archived.PinnedAt && now != archived.ArchivedAt {
			break
		}
		time.Sleep(time.Millisecond)
	}
	reset := update(SessionMetaPatch{Pinned: &enabled, Archived: &enabled})
	if !reset.Pinned || !reset.Archived || reset.PinnedAt == archived.PinnedAt || reset.ArchivedAt == archived.ArchivedAt || !reset.UpdatedAt.Equal(renamed.UpdatedAt) {
		t.Fatalf("re-enabled metadata did not receive fresh timestamps: %+v", reset)
	}
	noop := update(SessionMetaPatch{})
	if noop.PinnedAt != reset.PinnedAt || noop.ArchivedAt != reset.ArchivedAt || !noop.UpdatedAt.Equal(reset.UpdatedAt) {
		t.Fatalf("empty patch changed metadata: %+v", noop)
	}
	// Backdate activity so a coarse system clock cannot hide the next title change.
	backdatedTime := renamed.UpdatedAt.Add(-time.Hour)
	if _, err := st.db.ExecContext(ctx, `UPDATE sessions SET updated_at = ? WHERE session_id = 's1';`, backdatedTime.Format(time.RFC3339Nano)); err != nil {
		t.Fatal(err)
	}
	emptyTitle := " \n\t "
	if empty := update(SessionMetaPatch{Title: &emptyTitle}); empty.Title != "" || !empty.UpdatedAt.After(backdatedTime) {
		t.Fatalf("empty title was not trimmed and saved: %+v", empty)
	}
	if _, err := st.UpdateSessionMeta(ctx, "missing", SessionMetaPatch{Pinned: &enabled}); !errors.Is(err, ErrNotFound) {
		t.Fatalf("missing session: got %v, want ErrNotFound", err)
	}
	canceledCtx, cancel := context.WithCancel(ctx)
	cancel()
	if _, err := st.UpdateSessionMeta(canceledCtx, "s1", SessionMetaPatch{Pinned: &disabled}); !errors.Is(err, context.Canceled) {
		t.Fatalf("canceled context: got %v, want context.Canceled", err)
	}
}

func TestUpdateSessionMetaRepairsMissingTimestamps(t *testing.T) {
	ctx := context.Background()
	st, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	if err := st.UpsertSession(ctx, Session{SessionID: "s1", Pinned: true, Archived: true}); err != nil {
		t.Fatal(err)
	}
	// Keep a legacy timestamp's exact stored representation on pin/archive-only updates.
	const legacyTimestamp = "2026-12-01 00:00:00"
	if _, err := st.db.ExecContext(ctx, `UPDATE sessions SET updated_at = ? WHERE session_id = 's1';`, legacyTimestamp); err != nil {
		t.Fatal(err)
	}
	enabled := true
	got, err := st.UpdateSessionMeta(ctx, "s1", SessionMetaPatch{Pinned: &enabled, Archived: &enabled})
	if err != nil || got.PinnedAt == "" || got.ArchivedAt == "" {
		t.Fatalf("enabled metadata did not repair missing timestamps: %+v err=%v", got, err)
	}
	var storedTimestamp string
	if err := st.db.QueryRowContext(ctx, `SELECT CAST(updated_at AS TEXT) FROM sessions WHERE session_id = 's1';`).Scan(&storedTimestamp); err != nil {
		t.Fatal(err)
	}
	if storedTimestamp != legacyTimestamp {
		t.Fatalf("pin/archive changed stored activity timestamp: %q", storedTimestamp)
	}
}

func TestSessionUpsertAndDiscoveryPreserveMetadata(t *testing.T) {
	ctx := context.Background()
	st, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	const stamp = "2026-12-01T00:00:00Z"
	if err := st.UpsertSession(ctx, Session{
		SessionID: "s1", ProjectID: "old", Cwd: "/old", Pool: PoolSandbox,
		Title: "User title", Pinned: true, PinnedAt: stamp, Archived: true, ArchivedAt: stamp,
	}); err != nil {
		t.Fatal(err)
	}
	if err := st.UpsertSession(ctx, Session{SessionID: "s1", ProjectID: "old", Cwd: "/old", PinnedAt: "replacement", ArchivedAt: "replacement"}); err != nil {
		t.Fatal(err)
	}
	afterUpsert, err := st.GetSession(ctx, "s1")
	if err != nil || afterUpsert.Title != "User title" || !afterUpsert.Pinned || afterUpsert.PinnedAt != stamp || !afterUpsert.Archived || afterUpsert.ArchivedAt != stamp {
		t.Fatalf("upsert replaced metadata: %+v err=%v", afterUpsert, err)
	}
	if err := st.UpdateSessionDiscoveryMeta(ctx, "s1", "new", "/new", PoolSandbox, "Discovered title"); err != nil {
		t.Fatal(err)
	}
	got, err := st.GetSession(ctx, "s1")
	if err != nil || got.Title != "User title" || !got.Pinned || got.PinnedAt != stamp || !got.Archived || got.ArchivedAt != stamp || !got.UpdatedAt.Equal(afterUpsert.UpdatedAt) {
		t.Fatalf("discovery replaced user metadata: %+v err=%v", got, err)
	}
	if got.ProjectID != "new" || got.Cwd != "/new" || got.Pool != PoolSandbox {
		t.Fatalf("discovery metadata was not updated: %+v", got)
	}
	if err := st.UpsertSession(ctx, Session{SessionID: "untitled"}); err != nil {
		t.Fatal(err)
	}
	if err := st.UpdateSessionDiscoveryMeta(ctx, "untitled", "", "/new", "", "Discovered title"); err != nil {
		t.Fatal(err)
	}
	if got, err := st.GetSession(ctx, "untitled"); err != nil || got.Title != "Discovered title" {
		t.Fatalf("discovery did not fill empty title: %+v err=%v", got, err)
	}
	if err := st.UpdateSessionDiscoveryMeta(ctx, "missing", "", "", "", ""); !errors.Is(err, ErrNotFound) {
		t.Fatalf("missing discovery session: got %v, want ErrNotFound", err)
	}
}

func TestListSessionsFilteredOrdering(t *testing.T) {
	ctx := context.Background()
	st, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	baseTime := time.Date(2026, 12, 1, 0, 0, 0, 0, time.UTC)
	rows := []struct {
		id, project, status string
		pinHour             int
		archived            bool
		updateHour          int
	}{
		{"wait-pin-old", "p1", StatusWaitingPermission, 1, false, 99},
		{"wait-pin-new", "p1", StatusWaitingPermission, 2, false, 1},
		{"wait-unpinned", "p1", StatusWaitingPermission, 0, false, 100},
		{"running", "p1", StatusRunning, 0, false, 100},
		{"idle-pin-new", "p1", StatusIdle, 3, false, 1},
		{"idle-pin-tie-new", "p1", StatusIdle, 2, false, 10},
		{"idle-pin-tie-old", "p1", StatusIdle, 2, false, 5},
		{"idle-pin-old", "p1", StatusIdle, 1, true, 99},
		{"cli-new", "", StatusIdle, 0, true, 100},
		{"cli-old", "", StatusIdle, 0, false, 99},
		{"other-project", "p2", StatusIdle, 0, false, 98},
	}
	for _, row := range rows {
		sess := Session{SessionID: row.id, ProjectID: row.project, Status: row.status, Pinned: row.pinHour > 0, Archived: row.archived, UpdatedAt: baseTime.Add(time.Duration(row.updateHour) * time.Hour)}
		if sess.Pinned {
			sess.PinnedAt = baseTime.Add(time.Duration(row.pinHour) * time.Hour).Format(time.RFC3339Nano)
		}
		if err := st.UpsertSession(ctx, sess); err != nil {
			t.Fatal(err)
		}
	}
	allIDs := []string{"wait-pin-new", "wait-pin-old", "wait-unpinned", "running", "idle-pin-new", "idle-pin-tie-new", "idle-pin-tie-old", "idle-pin-old", "cli-new", "cli-old", "other-project"}
	assertIDs := func(got []Session, want []string) {
		t.Helper()
		ids := make([]string, len(got))
		for i := range got {
			ids[i] = got[i].SessionID
		}
		if !slices.Equal(ids, want) {
			t.Fatalf("session order: got %v, want %v", ids, want)
		}
	}
	all, err := st.ListSessions(ctx, "")
	if err != nil {
		t.Fatal(err)
	}
	assertIDs(all, allIDs)
	for _, tc := range []struct {
		project         string
		includeArchived bool
		want            []string
	}{
		{"", true, allIDs},
		{"", false, append(slices.Clone(allIDs[:7]), "cli-old", "other-project")},
		{"p1", true, allIDs[:8]},
		{"p1", false, allIDs[:7]},
		{"_none", true, []string{"cli-new", "cli-old"}},
		{"_none", false, []string{"cli-old"}},
		{"__none__", true, []string{"cli-new", "cli-old"}},
		{"__none__", false, []string{"cli-old"}},
		{"p2", false, []string{"other-project"}},
		{"missing", false, nil},
	} {
		got, err := st.ListSessionsFiltered(ctx, tc.project, tc.includeArchived)
		if err != nil {
			t.Fatalf("filter %q includeArchived=%t: %v", tc.project, tc.includeArchived, err)
		}
		assertIDs(got, tc.want)
	}
}
