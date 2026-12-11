package store

import (
	"context"
	"encoding/json"
	"strings"
	"testing"
	"time"
	"unicode/utf8"
)

func TestSearchSessions(t *testing.T) {
	st, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	ctx := context.Background()
	updatedAt := time.Date(2026, 12, 11, 6, 0, 0, 0, time.UTC)
	sessions := []Session{
		{SessionID: "pinned-old", ProjectID: "p1", Title: "Needle pinned old", Pinned: true, UpdatedAt: updatedAt},
		{SessionID: "pinned-new", ProjectID: "p2", Title: "NEEDLE pinned new", Pinned: true, UpdatedAt: updatedAt.Add(time.Hour)},
		{SessionID: "title-old", ProjectID: "p1", Title: "Needle title old", UpdatedAt: updatedAt.Add(2 * time.Hour)},
		{SessionID: "title-new", ProjectID: "p2", Title: "Needle title new", UpdatedAt: updatedAt.Add(3 * time.Hour)},
		{SessionID: "archived-title", Title: "Needle archived", Archived: true, UpdatedAt: updatedAt.Add(4 * time.Hour)},
		{SessionID: "message-old", ProjectID: "p1", Title: "Earlier conversation", UpdatedAt: updatedAt.Add(6 * time.Hour)},
		{SessionID: "message-new", ProjectID: "p2", Title: "Later conversation", Pinned: true, UpdatedAt: updatedAt},
		{SessionID: "archived-message", Title: "Old conversation", Archived: true},
		{SessionID: "thought", Title: "Internal reasoning"},
		{SessionID: "metadata", Title: "Metadata"},
		{SessionID: "percent-title", Title: "100% complete"},
		{SessionID: "underscore-title", Title: "snake_case"},
		{SessionID: "backslash-title", Title: `folder\name`},
		{SessionID: "percent-message", Title: "Percent"},
		{SessionID: "underscore-message", Title: "Underscore"},
		{SessionID: "backslash-message", Title: "Backslash"},
		{SessionID: "wildcard-decoy", Title: "100X complete snakeXcase folderXname"},
		{SessionID: "large", Title: "Large payload"},
		{SessionID: "unsupported", Title: "Other events"},
		{SessionID: "malformed", Title: "Invalid payload"},
	}
	byID := make(map[string]Session)
	for _, session := range sessions {
		if session.UpdatedAt.IsZero() {
			session.UpdatedAt = updatedAt
		}
		if err := st.UpsertSession(ctx, session); err != nil {
			t.Fatal(err)
		}
		byID[session.SessionID] = session
	}
	appendEvent := func(id, eventType string, payload any) int64 {
		t.Helper()
		event, err := st.AppendEvent(ctx, id, eventType, payload)
		if err != nil {
			t.Fatal(err)
		}
		return event.Seq
	}
	oldSeq := appendEvent("message-old", "session.update", map[string]any{"kind": "message_chunk", "text": "Needle older answer"})
	appendEvent("message-new", "turn.started", map[string]any{"user_message": "Needle user prompt"})
	newSeq := appendEvent("message-new", "session.update", map[string]any{"kind": "message_chunk", "delta": "Needle latest answer"})
	appendEvent("message-new", "session.update", map[string]any{"kind": "thought_chunk", "text": "Needle hidden thought"})
	appendEvent("message-old", "session.update", map[string]any{"kind": "message_chunk", "text": "Different response", "extra": "Needle"})
	archivedSeq := appendEvent("archived-message", "session.update", map[string]any{"kind": "user_message_chunk", "text": "Needle archived answer"})
	appendEvent("pinned-old", "turn.started", map[string]any{"user_message": "Needle title must win"})
	appendEvent("title-old", "session.update", map[string]any{"kind": "message_chunk", "text": "Needle title must win"})
	appendEvent("thought", "session.update", map[string]any{"kind": "thought_chunk", "text": "thought-only-token"})
	appendEvent("metadata", "turn.started", map[string]any{"user_message": "Ordinary message", "key-only-token": true})
	appendEvent("metadata", "session.update", map[string]any{"kind": "message_chunk", "text": "Ordinary response", "extra": "value-only-token"})
	percentSeq := appendEvent("percent-message", "turn.started", map[string]any{"user_message": "100% complete"})
	underscoreSeq := appendEvent("underscore-message", "session.update", map[string]any{"kind": "user_message_chunk", "delta": "snake_case"})
	backslashSeq := appendEvent("backslash-message", "session.update", map[string]any{"kind": "message_chunk", "text": `folder\name`})
	appendEvent("wildcard-decoy", "turn.started", map[string]any{"user_message": "100X complete snakeXcase folderXname"})
	appendEvent("large", "turn.started", map[string]any{"user_message": "oversized-token " + strings.Repeat("x", 262144)})
	appendEvent("unsupported", "turn.completed", map[string]any{"user_message": "event-only-token"})
	appendEvent("unsupported", "session.update", map[string]any{"kind": "tool_call", "text": "tool-only-token"})
	appendEvent("malformed", "session.update", json.RawMessage(`{"kind":"message_chunk","text":"broken-token"`))

	type wantHit struct {
		id, source string
		seq        int64
		snippet    string
	}
	titles := []wantHit{
		{"pinned-new", "title", 0, "NEEDLE pinned new"},
		{"pinned-old", "title", 0, "Needle pinned old"},
		{"title-new", "title", 0, "Needle title new"},
		{"title-old", "title", 0, "Needle title old"},
	}
	all := append(append([]wantHit{}, titles...),
		wantHit{"message-new", "message", newSeq, "Needle latest answer"},
		wantHit{"message-old", "message", oldSeq, "Needle older answer"})
	for _, tc := range []struct {
		name, query     string
		limit           int
		includeArchived bool
		want            []wantHit
		truncated       bool
	}{
		{name: "empty", query: "", limit: 20},
		{name: "whitespace", query: " \t\n ", limit: 20},
		{name: "no match", query: "absent-token", limit: 20},
		{name: "titles win and messages deduplicate", query: "nEeDlE", limit: 20, want: all},
		{name: "trim query", query: "  Needle  ", limit: 20, want: all},
		{name: "include archived", query: "needle", limit: 20, includeArchived: true, want: []wantHit{
			titles[0], titles[1], {"archived-title", "title", 0, "Needle archived"}, titles[2], titles[3],
			{"archived-message", "message", archivedSeq, "Needle archived answer"}, all[4], all[5],
		}},
		{name: "title limit", query: "needle", limit: 2, want: titles[:2], truncated: true},
		{name: "message exceeds title limit", query: "needle", limit: 4, want: titles, truncated: true},
		{name: "exact limit", query: "needle", limit: 6, want: all},
		{name: "message limit", query: "answer", limit: 1, want: all[4:5], truncated: true},
		{name: "single message", query: "latest answer", limit: 1, want: all[4:5]},
		{name: "percent literal", query: "%", limit: 20, want: []wantHit{
			{"percent-title", "title", 0, "100% complete"}, {"percent-message", "message", percentSeq, "100% complete"},
		}},
		{name: "underscore literal", query: "_", limit: 20, want: []wantHit{
			{"underscore-title", "title", 0, "snake_case"}, {"underscore-message", "message", underscoreSeq, "snake_case"},
		}},
		{name: "backslash literal", query: `\`, limit: 20, want: []wantHit{
			{"backslash-title", "title", 0, `folder\name`}, {"backslash-message", "message", backslashSeq, `folder\name`},
		}},
		{name: "JSON key rejected", query: "key-only-token", limit: 20},
		{name: "user message key rejected", query: "user_message", limit: 20},
		{name: "chunk kind rejected", query: "message_chunk", limit: 20},
		{name: "other JSON value rejected", query: "value-only-token", limit: 20},
		{name: "thought excluded", query: "thought-only-token", limit: 20},
		{name: "oversized payload excluded", query: "oversized-token", limit: 20},
		{name: "other event excluded", query: "event-only-token", limit: 20},
		{name: "other kind excluded", query: "tool-only-token", limit: 20},
		{name: "malformed payload skipped", query: "broken-token", limit: 20},
	} {
		t.Run(tc.name, func(t *testing.T) {
			hits, truncated, err := st.SearchSessions(ctx, tc.query, tc.limit, tc.includeArchived)
			if err != nil {
				t.Fatal(err)
			}
			if hits == nil || len(hits) != len(tc.want) || truncated != tc.truncated {
				t.Fatalf("hits=%+v, truncated=%v; want %d hits, truncated=%v", hits, truncated, len(tc.want), tc.truncated)
			}
			for i, want := range tc.want {
				hit := hits[i]
				session := byID[want.id]
				if hit.SessionID != want.id || hit.ProjectID != session.ProjectID || hit.Title != session.Title ||
					hit.Archived != session.Archived || hit.Pinned != session.Pinned || !hit.UpdatedAt.Equal(session.UpdatedAt) ||
					hit.MatchSource != want.source || hit.Seq != want.seq || hit.Snippet != want.snippet {
					t.Fatalf("hit %d: %+v; want %+v with metadata %+v", i, hit, want, session)
				}
			}
		})
	}
}

func TestSearchSessionsEmptyWithoutDatabase(t *testing.T) {
	st := &Store{}
	for _, query := range []string{"", " \t\n\u3000"} {
		t.Run(query, func(t *testing.T) {
			hits, truncated, err := st.SearchSessions(context.Background(), query, 20, false)
			if err != nil || hits == nil || len(hits) != 0 || truncated {
				t.Fatalf("hits=%+v, truncated=%v, err=%v", hits, truncated, err)
			}
		})
	}
}

func TestSearchSessionsSnippets(t *testing.T) {
	for _, tc := range []struct {
		name, text, query, want string
		leading, trailing       bool
	}{
		{name: "collapse whitespace", text: "  before\tNEEDLE\n\u3000after  ", query: "needle", want: "before NEEDLE after"},
		{name: "query whitespace", text: strings.Repeat("前", 200) + "two  words" + strings.Repeat("后", 200), query: "two  words", leading: true, trailing: true},
		{name: "CJK start", text: "目标🚀" + strings.Repeat("后", 250), query: "目标🚀", trailing: true},
		{name: "CJK middle", text: strings.Repeat("前", 250) + "目标🚀" + strings.Repeat("后", 250), query: "目标🚀", leading: true, trailing: true},
		{name: "CJK end", text: strings.Repeat("前", 250) + "目标🚀", query: "目标🚀", leading: true},
		{name: "first occurrence", text: strings.Repeat("前", 200) + "Needle" + strings.Repeat("中", 200) + "needle" + strings.Repeat("后", 200), query: "needle", leading: true, trailing: true},
		{name: "lowercase changes byte width", text: strings.Repeat("İ", 200) + "NEEDLE" + strings.Repeat("后", 200), query: "needle", leading: true, trailing: true},
	} {
		for _, source := range []string{"title", "message"} {
			t.Run(tc.name+"/"+source, func(t *testing.T) {
				st, err := Open(":memory:")
				if err != nil {
					t.Fatal(err)
				}
				defer st.Close()
				ctx := context.Background()
				session := Session{SessionID: "snippet", Title: "Unrelated"}
				if source == "title" {
					session.Title = tc.text
				}
				if err := st.UpsertSession(ctx, session); err != nil {
					t.Fatal(err)
				}
				if source == "message" {
					if _, err := st.AppendEvent(ctx, session.SessionID, "session.update", map[string]any{"kind": "message_chunk", "text": tc.text}); err != nil {
						t.Fatal(err)
					}
				}
				hits, truncated, err := st.SearchSessions(ctx, tc.query, 20, false)
				if err != nil || len(hits) != 1 || truncated {
					t.Fatalf("hits=%+v, truncated=%v, err=%v", hits, truncated, err)
				}
				snippet := hits[0].Snippet
				query := strings.Join(strings.Fields(tc.query), " ")
				if hits[0].MatchSource != source || !utf8.ValidString(snippet) || utf8.RuneCountInString(snippet) > 160 ||
					!strings.Contains(strings.ToLower(snippet), query) || strings.ContainsAny(snippet, "\t\n\u3000") ||
					strings.HasPrefix(snippet, "…") != tc.leading || strings.HasSuffix(snippet, "…") != tc.trailing {
					t.Fatalf("invalid snippet: %q", snippet)
				}
				if tc.want != "" && snippet != tc.want {
					t.Fatalf("snippet=%q, want %q", snippet, tc.want)
				}
				if tc.name == "first occurrence" && strings.ContainsAny(snippet, "后") {
					t.Fatalf("snippet centered on later occurrence: %q", snippet)
				}
			})
		}
	}
}

func TestSearchSessionsCandidateCap(t *testing.T) {
	st, err := Open(":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	ctx := context.Background()
	for _, id := range []string{"older", "burst"} {
		if err := st.UpsertSession(ctx, Session{SessionID: id, Title: "Unrelated"}); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := st.AppendEvent(ctx, "older", "turn.started", map[string]any{"user_message": "needle older"}); err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 500; i++ {
		if _, err := st.AppendEvent(ctx, "burst", "session.update", map[string]any{"kind": "message_chunk", "text": "needle burst"}); err != nil {
			t.Fatal(err)
		}
	}
	hits, truncated, err := st.SearchSessions(ctx, "needle", 20, false)
	if err != nil || len(hits) != 1 || hits[0].SessionID != "burst" || !truncated {
		t.Fatalf("hits=%+v, truncated=%v, err=%v; want truncated=true", hits, truncated, err)
	}
}
