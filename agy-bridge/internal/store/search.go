package store

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"
	"unicode/utf8"
)

// SessionSearchHit is the best title or latest message match for a session.
type SessionSearchHit struct {
	SessionID   string    `json:"session_id"`
	ProjectID   string    `json:"project_id"`
	Title       string    `json:"title"`
	Archived    bool      `json:"archived"`
	Pinned      bool      `json:"pinned"`
	MatchSource string    `json:"match_source"`
	Seq         int64     `json:"seq"`
	Snippet     string    `json:"snippet"`
	UpdatedAt   time.Time `json:"updated_at"`
}

// SearchSessions searches bridge metadata and plain message text, preferring titles.
func (s *Store) SearchSessions(ctx context.Context, query string, limit int, includeArchived bool) ([]SessionSearchHit, bool, error) {
	results := []SessionSearchHit{}
	query = strings.TrimSpace(query)
	if query == "" {
		return results, false, nil
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	lowerQuery := strings.ToLower(query)
	pattern := "%" + escapeLikePattern(lowerQuery) + "%"
	seen := make(map[string]bool)

	titleSQL := `SELECT session_id, project_id, title, archived, pinned, updated_at
FROM sessions WHERE LOWER(title) LIKE ? ESCAPE '\'`
	if !includeArchived {
		titleSQL += ` AND archived = 0`
	}
	titleSQL += ` ORDER BY pinned DESC, updated_at DESC LIMIT ?`
	rows, err := s.db.QueryContext(ctx, titleSQL, pattern, limit+1)
	if err != nil {
		return results, false, fmt.Errorf("search session titles: %w", err)
	}
	defer rows.Close()
	for rows.Next() {
		var hit SessionSearchHit
		var updatedAt string
		if err := rows.Scan(&hit.SessionID, &hit.ProjectID, &hit.Title, &hit.Archived, &hit.Pinned, &updatedAt); err != nil {
			return results, false, fmt.Errorf("scan session title match: %w", err)
		}
		hit.UpdatedAt = parseTime(updatedAt)
		hit.MatchSource = "title"
		hit.Snippet = sessionSearchSnippet(hit.Title, lowerQuery)
		results = append(results, hit)
		seen[hit.SessionID] = true
		if len(results) == limit+1 {
			return results[:limit], true, nil
		}
	}
	if err := rows.Err(); err != nil {
		return results, false, err
	}
	// Release the store's single connection before querying message candidates.
	_ = rows.Close()

	messageSQL := `SELECT s.session_id, s.project_id, s.title, s.archived, s.pinned, s.updated_at,
e.seq, e.type, e.payload_json
FROM events e JOIN sessions s ON s.session_id = e.session_id
WHERE e.type IN ('turn.started', 'session.update') AND length(e.payload_json) <= 262144
AND LOWER(e.payload_json) LIKE ? ESCAPE '\'`
	if !includeArchived {
		messageSQL += ` AND s.archived = 0`
	}
	messageSQL += ` ORDER BY e.seq DESC LIMIT 500`
	rows, err = s.db.QueryContext(ctx, messageSQL, pattern)
	if err != nil {
		return results, false, fmt.Errorf("search session messages: %w", err)
	}
	defer rows.Close()
	for rows.Next() {
		var hit SessionSearchHit
		var updatedAt, eventType, payload, text string
		if err := rows.Scan(&hit.SessionID, &hit.ProjectID, &hit.Title, &hit.Archived, &hit.Pinned, &updatedAt,
			&hit.Seq, &eventType, &payload); err != nil {
			return results, false, fmt.Errorf("scan session message match: %w", err)
		}
		if seen[hit.SessionID] {
			continue
		}
		if eventType == "turn.started" {
			var turn struct {
				UserMessage string `json:"user_message"`
			}
			if err := json.Unmarshal([]byte(payload), &turn); err != nil {
				continue
			}
			text = turn.UserMessage
		} else {
			kind, chunk, _, ok := extractCompactableChunk(eventType, payload)
			if !ok || kind == "thought_chunk" {
				continue
			}
			text = chunk
		}
		if !strings.Contains(strings.ToLower(text), lowerQuery) {
			continue
		}
		hit.UpdatedAt = parseTime(updatedAt)
		hit.MatchSource = "message"
		hit.Snippet = sessionSearchSnippet(text, lowerQuery)
		results = append(results, hit)
		seen[hit.SessionID] = true
		if len(results) == limit+1 {
			return results[:limit], true, nil
		}
	}
	return results, false, rows.Err()
}

func escapeLikePattern(query string) string {
	return strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`).Replace(query)
}

func sessionSearchSnippet(text, query string) string {
	text = strings.Join(strings.Fields(text), " ")
	runes := []rune(text)
	if len(runes) <= 160 {
		return text
	}
	query = strings.Join(strings.Fields(query), " ")
	lowerText := strings.ToLower(text)
	match := strings.Index(lowerText, query)
	matchStart := utf8.RuneCountInString(lowerText[:match])
	// Reserve a rune at each end for ellipses.
	start := max(0, matchStart-(158-utf8.RuneCountInString(query))/2)
	end := min(len(runes), start+158)
	start = max(0, end-158)
	snippet := string(runes[start:end])
	if start > 0 {
		snippet = "…" + snippet
	}
	if end < len(runes) {
		snippet += "…"
	}
	return snippet
}
