package permission

import (
	"testing"
)

func TestSelectAutoAllowOptionIDAndAutoApproveMatching(t *testing.T) {
	// 1. Prefer allow_once over allow_always over custom allow to avoid persisting global rules.
	got := SelectAutoAllowOptionID([]Option{
		{OptionID: "reject_once", Kind: "reject_once"},
		{OptionID: "allow_always", Kind: "allow_always"},
		{OptionID: "allow_once", Kind: "allow_once"},
	})
	if got != "allow_once" {
		t.Fatalf("expected allow_once, got %q", got)
	}

	// 2. Fall back to allow_always when allow_once absent.
	got = SelectAutoAllowOptionID([]Option{
		{OptionID: "reject_once", Kind: "reject_once"},
		{OptionID: "allow_always", Kind: "allow_always"},
	})
	if got != "allow_always" {
		t.Fatalf("expected allow_always, got %q", got)
	}

	// 3. Fall back to first allow-kind option; never select reject/deny options.
	got = SelectAutoAllowOptionID([]Option{
		{OptionID: "deny_1", Kind: "reject_always"},
		{OptionID: "allow_session", Kind: "allow_for_session"},
	})
	if got != "allow_session" {
		t.Fatalf("expected allow_session, got %q", got)
	}
	if rejectOnly := SelectAutoAllowOptionID([]Option{{OptionID: "reject_once", Kind: "reject_once"}}); rejectOnly != "" {
		t.Fatalf("must not select reject option, got %q", rejectOnly)
	}

	// 4. AutoApproveMatching resolves only matching session requests and unblocks waiters.
	q := NewQueue(nil)
	_, w1, err := q.Register(Request{
		ReqID:     "r1",
		SessionID: "sess-a",
		RiskLevel: RiskHigh,
		Options: []Option{
			{OptionID: "allow_once", Kind: "allow_once"},
			{OptionID: "reject_once", Kind: "reject_once"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}
	_, w2, err := q.Register(Request{
		ReqID:     "r2",
		SessionID: "sess-b",
		RiskLevel: RiskHigh,
		Options: []Option{
			{OptionID: "allow_always", Kind: "allow_always"},
			{OptionID: "reject_once", Kind: "reject_once"},
		},
	})
	if err != nil {
		t.Fatal(err)
	}

	decs := q.AutoApproveMatching(func(r *Request) bool { return r.SessionID == "sess-a" }, "auto_approve_all")
	if len(decs) != 1 || decs[0].ReqID != "r1" || decs[0].OptionID != "allow_once" || decs[0].ResolvedBy != "auto_approve_all" {
		t.Fatalf("unexpected decisions for sess-a: %+v", decs)
	}
	if d := <-w1; d.Status != StatusResolved || d.OptionID != "allow_once" {
		t.Fatalf("unexpected waiter decision for r1: %+v", d)
	}
	if q.PendingCount() != 1 {
		t.Fatalf("expected sess-b still pending, got PendingCount=%d", q.PendingCount())
	}

	// Global flush approves sess-b too.
	allDecs := q.AutoApproveMatching(func(*Request) bool { return true }, "auto_approve_all_global")
	if len(allDecs) != 1 || allDecs[0].ReqID != "r2" || allDecs[0].OptionID != "allow_always" {
		t.Fatalf("unexpected global decisions: %+v", allDecs)
	}
	if d := <-w2; d.Status != StatusResolved || d.OptionID != "allow_always" {
		t.Fatalf("unexpected waiter decision for r2: %+v", d)
	}
	if q.PendingCount() != 0 {
		t.Fatalf("expected 0 pending after global flush, got %d", q.PendingCount())
	}
}
