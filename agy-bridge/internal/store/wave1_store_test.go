package store

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestWALSplitPoolAndDBEpochPersistence(t *testing.T) {
	mem, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer mem.Close()
	if mem.roDB != mem.db {
		t.Fatal("expected :memory: store to reuse single writer connection")
	}
	if mem.DBEpoch() == "" {
		t.Fatal("expected non-empty db_epoch for :memory: store")
	}

	dbPath := filepath.Join(t.TempDir(), "bridge.db")
	st1, err := Open(dbPath)
	if err != nil {
		t.Fatal(err)
	}
	if st1.roDB == nil || st1.roDB == st1.db {
		_ = st1.Close()
		t.Fatal("expected file-backed store to open a dedicated read-only pool")
	}
	epoch1 := st1.DBEpoch()
	if epoch1 == "" {
		_ = st1.Close()
		t.Fatal("expected non-empty db_epoch")
	}
	if err := st1.Close(); err != nil {
		t.Fatal(err)
	}

	st2, err := Open(dbPath)
	if err != nil {
		t.Fatal(err)
	}
	defer st2.Close()
	if st2.DBEpoch() != epoch1 {
		t.Fatalf("db_epoch changed across reopen: got %q, want %q", st2.DBEpoch(), epoch1)
	}

	stOther, err := Open(filepath.Join(t.TempDir(), "bridge2.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer stOther.Close()
	if stOther.DBEpoch() == epoch1 {
		t.Fatalf("expected distinct db_epoch for recreated database, both were %q", epoch1)
	}
}

func TestSearchSessionsWithOptionsFiltersAndCJK(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "search.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	ctx := context.Background()

	_ = st.UpsertSession(ctx, Session{SessionID: "s1", ProjectID: "p1", Title: "Alpha"})
	_ = st.UpsertSession(ctx, Session{SessionID: "s2", ProjectID: "p2", Title: "Beta"})
	_, _ = st.AppendEvent(ctx, "s1", "turn.started", map[string]any{"user_message": "测 a<b>c 100%_raw\\path"})
	_, _ = st.AppendEvent(ctx, "s2", "session.update", map[string]any{"kind": "message_chunk", "text": "测试 assistant reply"})

	hits, _, err := st.SearchSessionsWithOptions(ctx, SessionSearchOptions{Query: "测", ProjectID: "p1", Limit: 10})
	if err != nil || len(hits) != 1 || hits[0].SessionID != "s1" {
		t.Fatalf("1-char CJK + project filter got hits=%+v err=%v", hits, err)
	}
	hits, _, err = st.SearchSessionsWithOptions(ctx, SessionSearchOptions{Query: "a<b>c", Limit: 10})
	if err != nil || len(hits) != 1 || hits[0].SessionID != "s1" {
		t.Fatalf("HTML-escaped JSON query got hits=%+v err=%v", hits, err)
	}
	hits, _, err = st.SearchSessionsWithOptions(ctx, SessionSearchOptions{Query: "测", Role: "assistant", Limit: 10})
	if err != nil || len(hits) != 1 || hits[0].SessionID != "s2" {
		t.Fatalf("role=assistant filter got hits=%+v err=%v", hits, err)
	}
	if snip := sessionSearchSnippet(strings.Repeat("x", 200), "missing"); !strings.HasSuffix(snip, "…") {
		t.Fatalf("expected graceful truncated snippet when query absent, got %q", snip)
	}
}

func TestReadCursorAttentionAndCompactionGuards(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "read.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	ctx := context.Background()

	_ = st.UpsertSession(ctx, Session{SessionID: "parent", ProjectID: "p1", Status: StatusIdle})
	e1, _ := st.AppendEvent(ctx, "parent", "session.update", map[string]any{"kind": "message_chunk", "text": "part1 "})
	e2, _ := st.AppendEvent(ctx, "parent", "session.update", map[string]any{"kind": "message_chunk", "text": "part2"})
	doneEv, _ := st.AppendEvent(ctx, "parent", "turn.completed", map[string]any{"stop_reason": "end_turn"})

	// Child referencing e1 prevents deleting e1 during compaction.
	_ = st.UpsertSession(ctx, Session{SessionID: "child", ProjectID: "p1", ParentSessionID: "parent", BranchFromSeq: e1.Seq})
	if removed, err := st.CompactSessionChunks(ctx, "parent"); err != nil || removed != 0 {
		t.Fatalf("expected branch_from_seq anchor %d to block merging with %d, removed=%d err=%v", e1.Seq, e2.Seq, removed, err)
	}

	sessions, err := st.ListSessions(ctx, "p1")
	if err != nil {
		t.Fatal(err)
	}
	if err := st.PopulateSessionAttention(ctx, sessions, map[string]int{}); err != nil {
		t.Fatal(err)
	}
	var parent Session
	for _, s := range sessions {
		if s.SessionID == "parent" {
			parent = s
		}
	}
	if !parent.HasUnread || parent.LatestSeq != doneEv.Seq || parent.AttentionState != "unread_done" {
		t.Fatalf("unexpected unread parent state: %+v", parent)
	}

	rs, err := st.MarkSessionRead(ctx, "parent", 0, 0)
	if err != nil || rs.LastReadSeq != doneEv.Seq || rs.HasUnread || rs.AttentionState != "idle" {
		t.Fatalf("unexpected MarkSessionRead state: %+v err=%v", rs, err)
	}
	// Monotonic: lower seq does not move cursor backward.
	rs2, err := st.MarkSessionRead(ctx, "parent", e1.Seq, 0)
	if err != nil || rs2.LastReadSeq != doneEv.Seq {
		t.Fatalf("expected monotonic last_read_seq=%d, got %+v err=%v", doneEv.Seq, rs2, err)
	}
	// Clamped: requested seq above latestSeq does not overshoot past actual conversation events.
	rs3, err := st.MarkSessionRead(ctx, "parent", doneEv.Seq+500, 0)
	if err != nil || rs3.LastReadSeq != doneEv.Seq || rs3.HasUnread {
		t.Fatalf("expected clamped last_read_seq=%d, got %+v err=%v", doneEv.Seq, rs3, err)
	}

	if got := ComputeAttentionState(StatusError, true, 1); got != "permission_pending" {
		t.Fatalf("expected permission_pending highest precedence, got %q", got)
	}
	if got := ComputeAttentionState(StatusError, true, 0); got != "error" {
		t.Fatalf("expected error over unread, got %q", got)
	}
	if got := ComputeAttentionState(StatusRunning, true, 0); got != "running" {
		t.Fatalf("expected running over unread, got %q", got)
	}

	// Permission monotonic transition & attachment atomic session check.
	_ = st.SavePermission(ctx, PermissionRecord{ReqID: "p1", SessionID: "parent", RPCID: "1", RiskLevel: "low", Status: PermStatusPending})
	if err := st.ResolvePermission(ctx, "p1", PermStatusResolved, "allow_once", time.Now().UTC()); err != nil {
		t.Fatal(err)
	}
	if err := st.ResolvePermission(ctx, "p1", PermStatusCancelled, "", time.Now().UTC()); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound re-resolving non-pending permission, got %v", err)
	}
	_ = st.SavePermission(ctx, PermissionRecord{ReqID: "p1", SessionID: "parent", RPCID: "1", RiskLevel: "low", Status: PermStatusPending})
	if rec, _ := st.GetPermission(ctx, "p1"); rec == nil || rec.Status != PermStatusResolved {
		t.Fatalf("SavePermission regressed resolved permission: %+v", rec)
	}

	attFile := filepath.Join(t.TempDir(), "upload.txt")
	_ = os.WriteFile(attFile, []byte("hi"), 0600)
	if err := st.SaveAttachmentIfSessionExists(ctx, Attachment{AttachmentID: "a1", SessionID: "missing", DiskPath: attFile}); !errors.Is(err, ErrNotFound) {
		t.Fatalf("expected ErrNotFound for missing session attachment, got %v", err)
	}
	if err := st.SaveAttachmentIfSessionExists(ctx, Attachment{AttachmentID: "a1", SessionID: "parent", DiskPath: attFile}); err != nil {
		t.Fatal(err)
	}
	if err := st.DeleteSession(ctx, "parent"); err != nil {
		t.Fatal(err)
	}
	if _, statErr := os.Stat(attFile); !os.IsNotExist(statErr) {
		t.Fatalf("expected attachment file deleted with session, statErr=%v", statErr)
	}
}
