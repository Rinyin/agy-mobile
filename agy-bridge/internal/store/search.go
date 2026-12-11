package store

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const searchMessageCandidateLimit = 500

// SessionSearchOptions controls cross-session metadata and transcript substring search.
type SessionSearchOptions struct {
	Query           string
	Limit           int
	IncludeArchived bool
	ProjectID       string // "", "_none", "__none__", or concrete project_id
	Role            string // "", "user", "assistant"
}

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
	return s.SearchSessionsWithOptions(ctx, SessionSearchOptions{
		Query:           query,
		Limit:           limit,
		IncludeArchived: includeArchived,
	})
}

// SearchSessionsWithOptions searches session titles and durable plain message text using the
// read-only SQLite pool when available, supporting literal LIKE wildcard escaping, full 1-2 char
// CJK substring accuracy, optional project/role/archive filters, and an accurate truncated flag.
func (s *Store) SearchSessionsWithOptions(ctx context.Context, opts SessionSearchOptions) ([]SessionSearchHit, bool, error) {
	results := []SessionSearchHit{}
	query := strings.TrimSpace(opts.Query)
	if query == "" {
		return results, false, nil
	}
	limit := opts.Limit
	if limit <= 0 {
		limit = 20
	}
	role := strings.ToLower(strings.TrimSpace(opts.Role))
	projectID := strings.TrimSpace(opts.ProjectID)

	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	rdb := s.readDB()

	lowerQuery := strings.ToLower(query)
	pattern := "%" + escapeLikePattern(lowerQuery) + "%"
	jsonLowerQuery := strings.ToLower(jsonStringInner(query))
	jsonPattern := "%" + escapeLikePattern(jsonLowerQuery) + "%"
	unicodeCased := hasNonASCIICasedRune(query)
	seen := make(map[string]bool)

	appendSessionFilters := func(prefix string, filters []string, args []any) ([]string, []any) {
		switch projectID {
		case "":
		case "_none", "__none__":
			filters = append(filters, prefix+"project_id = ''")
		default:
			filters = append(filters, prefix+"project_id = ?")
			args = append(args, projectID)
		}
		if !opts.IncludeArchived {
			filters = append(filters, prefix+"archived = 0")
		}
		return filters, args
	}

	if role == "" {
		var titleFilters []string
		var titleArgs []any
		if !unicodeCased {
			titleFilters = append(titleFilters, `LOWER(title) LIKE ? ESCAPE '\'`)
			titleArgs = append(titleArgs, pattern)
		}
		titleFilters, titleArgs = appendSessionFilters("", titleFilters, titleArgs)
		titleSQL := `SELECT session_id, project_id, title, archived, pinned, updated_at FROM sessions`
		if len(titleFilters) > 0 {
			titleSQL += ` WHERE ` + strings.Join(titleFilters, ` AND `)
		}
		titleSQL += ` ORDER BY pinned DESC, updated_at DESC`
		if !unicodeCased {
			titleSQL += ` LIMIT ?`
			titleArgs = append(titleArgs, limit+1)
		}

		rows, err := rdb.QueryContext(ctx, titleSQL, titleArgs...)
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
			if unicodeCased && !strings.Contains(strings.ToLower(hit.Title), lowerQuery) {
				continue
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
		_ = rows.Close()
	}

	var msgFilters []string
	var msgArgs []any
	if role == "assistant" {
		msgFilters = append(msgFilters, `e.type = 'session.update'`)
	} else {
		msgFilters = append(msgFilters, `e.type IN ('turn.started', 'session.update')`)
	}
	msgFilters = append(msgFilters, `length(e.payload_json) <= 262144`)
	if !unicodeCased {
		if jsonPattern != pattern {
			msgFilters = append(msgFilters, `(LOWER(e.payload_json) LIKE ? ESCAPE '\' OR LOWER(e.payload_json) LIKE ? ESCAPE '\')`)
			msgArgs = append(msgArgs, pattern, jsonPattern)
		} else {
			msgFilters = append(msgFilters, `LOWER(e.payload_json) LIKE ? ESCAPE '\'`)
			msgArgs = append(msgArgs, pattern)
		}
	}
	msgFilters, msgArgs = appendSessionFilters("s.", msgFilters, msgArgs)
	msgArgs = append(msgArgs, searchMessageCandidateLimit+1)

	messageSQL := `SELECT s.session_id, s.project_id, s.title, s.archived, s.pinned, s.updated_at,
e.seq, e.type, e.payload_json
FROM events e JOIN sessions s ON s.session_id = e.session_id
WHERE ` + strings.Join(msgFilters, ` AND `) + ` ORDER BY e.seq DESC LIMIT ?`

	rows, err := rdb.QueryContext(ctx, messageSQL, msgArgs...)
	if err != nil {
		return results, false, fmt.Errorf("search session messages: %w", err)
	}
	defer rows.Close()

	scanned := 0
	truncated := false
	for rows.Next() {
		scanned++
		if scanned > searchMessageCandidateLimit {
			truncated = true
			break
		}
		var hit SessionSearchHit
		var updatedAt, eventType, payload, text, msgRole string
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
			msgRole = "user"
		} else {
			kind, chunk, _, ok := extractCompactableChunk(eventType, payload)
			if !ok || kind == "thought_chunk" {
				continue
			}
			text = chunk
			if kind == "user_message_chunk" {
				msgRole = "user"
			} else {
				msgRole = "assistant"
			}
		}
		if role != "" && msgRole != role {
			continue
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
	return results, truncated, rows.Err()
}

func escapeLikePattern(query string) string {
	return strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`).Replace(query)
}

func jsonStringInner(s string) string {
	b, err := json.Marshal(s)
	if err != nil || len(b) < 2 {
		return s
	}
	return string(b[1 : len(b)-1])
}

func hasNonASCIICasedRune(s string) bool {
	for _, r := range s {
		if r > unicode.MaxASCII && (unicode.IsUpper(r) || unicode.IsLower(r) || unicode.IsTitle(r)) {
			return true
		}
	}
	return false
}

func sessionSearchSnippet(text, query string) string {
	text = strings.Join(strings.Fields(text), " ")
	runes := []rune(text)
	if len(runes) <= 160 {
		return text
	}
	lowerQuery := strings.ToLower(strings.Join(strings.Fields(query), " "))
	if lowerQuery == "" {
		return string(runes[:159]) + "…"
	}
	lowerText := strings.ToLower(text)
	match := strings.Index(lowerText, lowerQuery)
	if match < 0 {
		return string(runes[:159]) + "…"
	}
	// Map byte offset inside lowerText back to the exact rune index in original text so
	// case-fold expansion (e.g. 'İ' -> "i\u0307") never shifts or clips the snippet center.
	matchStart := 0
	lowerBytes := 0
	for i, r := range runes {
		lowerBytes += len(strings.ToLower(string(r)))
		if lowerBytes > match {
			matchStart = i
			break
		}
	}
	// Reserve a rune at each end for ellipses.
	queryRunes := utf8.RuneCountInString(lowerQuery)
	start := max(0, matchStart-(158-queryRunes)/2)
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
