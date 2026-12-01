package store

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const (
	DefaultMaxEventsPerSession = 50000
	DefaultRetentionInterval   = time.Hour
	DefaultAttachmentTTL       = 7 * 24 * time.Hour
)

// RetentionOptions configures the background database and attachment cleanup worker.
type RetentionOptions struct {
	Interval            time.Duration
	AttachmentTTL       time.Duration
	MaxEventsPerSession int
	UploadDir           string
	Logger              *slog.Logger
}

// StartRetentionWorker launches a background goroutine that periodically cleans expired attachments,
// compacts consecutive streaming chunk events, and prunes sessions exceeding MaxEventsPerSession.
func (s *Store) StartRetentionWorker(ctx context.Context, opts RetentionOptions) {
	if opts.Interval <= 0 {
		opts.Interval = DefaultRetentionInterval
	}
	if opts.AttachmentTTL <= 0 {
		opts.AttachmentTTL = DefaultAttachmentTTL
	}
	if opts.MaxEventsPerSession <= 0 {
		opts.MaxEventsPerSession = DefaultMaxEventsPerSession
	}
	logger := opts.Logger
	if logger == nil {
		logger = slog.Default()
	}

	go func() {
		ticker := time.NewTicker(opts.Interval)
		defer ticker.Stop()

		// Run one initial maintenance sweep shortly after startup.
		s.runRetentionPass(ctx, opts, logger)

		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				s.runRetentionPass(ctx, opts, logger)
			}
		}
	}()
}

func (s *Store) runRetentionPass(ctx context.Context, opts RetentionOptions, logger *slog.Logger) {
	passCtx, cancel := context.WithTimeout(ctx, 2*time.Minute)
	defer cancel()

	if removed, err := s.CleanupExpiredAttachments(passCtx, opts.AttachmentTTL, opts.UploadDir); err != nil {
		logger.Warn("retention: cleanup expired attachments failed", "err", err)
	} else if removed > 0 {
		logger.Info("retention: removed expired attachments", "count", removed)
	}

	sessions, err := s.ListSessions(passCtx, "")
	if err != nil {
		logger.Warn("retention: list sessions failed", "err", err)
		return
	}

	for _, sess := range sessions {
		if passCtx.Err() != nil {
			return
		}
		if sess.Status == StatusIdle || sess.Status == StatusError {
			if merged, err := s.CompactSessionChunks(passCtx, sess.SessionID); err != nil {
				logger.Warn("retention: compact chunks failed", "session_id", sess.SessionID, "err", err)
			} else if merged > 0 {
				logger.Debug("retention: compacted chunk events", "session_id", sess.SessionID, "removed_fragments", merged)
			}
		}
		if pruned, err := s.PruneSessionEvents(passCtx, sess.SessionID, opts.MaxEventsPerSession); err != nil {
			logger.Warn("retention: prune events failed", "session_id", sess.SessionID, "err", err)
		} else if pruned > 0 {
			logger.Info("retention: pruned old events", "session_id", sess.SessionID, "pruned", pruned)
		}
	}
}

// CleanupExpiredAttachments deletes attachments older than ttl from disk and SQLite.
func (s *Store) CleanupExpiredAttachments(ctx context.Context, ttl time.Duration, uploadDir string) (int, error) {
	cutoff := time.Now().UTC().Add(-ttl).Format(time.RFC3339Nano)

	rows, err := s.db.QueryContext(ctx,
		`SELECT attachment_id, disk_path FROM attachments WHERE created_at < ?;`,
		cutoff,
	)
	if err != nil {
		return 0, fmt.Errorf("query expired attachments: %w", err)
	}

	type expiredItem struct {
		id       string
		diskPath string
	}
	var expired []expiredItem
	for rows.Next() {
		var item expiredItem
		if err := rows.Scan(&item.id, &item.diskPath); err != nil {
			_ = rows.Close()
			return 0, err
		}
		expired = append(expired, item)
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return 0, err
	}
	_ = rows.Close()

	removed := 0
	for _, item := range expired {
		if item.diskPath != "" {
			if err := os.Remove(item.diskPath); err != nil && !errors.Is(err, os.ErrNotExist) {
				return removed, fmt.Errorf("remove expired attachment file %s: %w", item.diskPath, err)
			}
		}
		if _, err := s.db.ExecContext(ctx, `DELETE FROM attachments WHERE attachment_id = ?;`, item.id); err != nil {
			return removed, fmt.Errorf("delete expired attachment row %s: %w", item.id, err)
		}
		removed++
	}

	// Best-effort cleanup of empty session directories inside uploadDir.
	if uploadDir != "" {
		if entries, err := os.ReadDir(uploadDir); err == nil {
			for _, ent := range entries {
				if ent.IsDir() {
					sub := filepath.Join(uploadDir, ent.Name())
					if subEntries, err := os.ReadDir(sub); err == nil && len(subEntries) == 0 {
						_ = os.Remove(sub)
					}
				}
			}
		}
	}

	return removed, nil
}

// CompactSessionChunks merges consecutive message_chunk or thought_chunk session.update events
// into the last event of each run (preserving its seq so after_seq cursors remain monotonic and lossless).
// Returns the number of redundant fragment rows removed.
func (s *Store) CompactSessionChunks(ctx context.Context, sessionID string) (int, error) {
	rows, err := s.db.QueryContext(ctx,
		`SELECT seq, type, payload_json FROM events WHERE session_id = ? ORDER BY seq ASC;`,
		sessionID,
	)
	if err != nil {
		return 0, fmt.Errorf("load events for compaction: %w", err)
	}

	type rawRow struct {
		seq     int64
		evType  string
		payload string
	}
	var all []rawRow
	for rows.Next() {
		var r rawRow
		if err := rows.Scan(&r.seq, &r.evType, &r.payload); err != nil {
			_ = rows.Close()
			return 0, err
		}
		all = append(all, r)
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return 0, err
	}
	_ = rows.Close()

	if len(all) < 2 {
		return 0, nil
	}

	type mergeOp struct {
		keepSeq     int64
		mergedJSON  string
		deleteSeqs  []int64
	}
	var ops []mergeOp

	var (
		runKind string
		runRows []rawRow
		runBuf  strings.Builder
		runObj  map[string]any
	)

	flushRun := func() {
		if len(runRows) >= 2 && runObj != nil {
			runObj["text"] = runBuf.String()
			delete(runObj, "delta")
			mergedBytes, err := json.Marshal(runObj)
			if err == nil {
				del := make([]int64, 0, len(runRows)-1)
				for i := 0; i < len(runRows)-1; i++ {
					del = append(del, runRows[i].seq)
				}
				ops = append(ops, mergeOp{
					keepSeq:    runRows[len(runRows)-1].seq,
					mergedJSON: string(mergedBytes),
					deleteSeqs: del,
				})
			}
		}
		runKind = ""
		runRows = nil
		runBuf.Reset()
		runObj = nil
	}

	for _, r := range all {
		kind, text, obj, ok := extractCompactableChunk(r.evType, r.payload)
		if !ok {
			flushRun()
			continue
		}
		if runKind != "" && runKind != kind {
			flushRun()
		}
		runKind = kind
		runRows = append(runRows, r)
		runBuf.WriteString(text)
		runObj = obj
	}
	flushRun()

	if len(ops) == 0 {
		return 0, nil
	}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, fmt.Errorf("begin compaction tx: %w", err)
	}
	defer tx.Rollback()

	removed := 0
	for _, op := range ops {
		if _, err := tx.ExecContext(ctx, `UPDATE events SET payload_json = ? WHERE seq = ?;`, op.mergedJSON, op.keepSeq); err != nil {
			return 0, fmt.Errorf("update compacted chunk seq %d: %w", op.keepSeq, err)
		}
		for _, seq := range op.deleteSeqs {
			if _, err := tx.ExecContext(ctx, `DELETE FROM events WHERE seq = ?;`, seq); err != nil {
				return 0, fmt.Errorf("delete compacted fragment seq %d: %w", seq, err)
			}
			removed++
		}
	}

	if err := tx.Commit(); err != nil {
		return 0, fmt.Errorf("commit compaction tx: %w", err)
	}
	return removed, nil
}

// PruneSessionEvents trims oldest events when a session exceeds maxEvents.
func (s *Store) PruneSessionEvents(ctx context.Context, sessionID string, maxEvents int) (int, error) {
	if maxEvents <= 0 {
		maxEvents = DefaultMaxEventsPerSession
	}
	var count int
	if err := s.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM events WHERE session_id = ?;`, sessionID).Scan(&count); err != nil {
		return 0, fmt.Errorf("count session events: %w", err)
	}
	excess := count - maxEvents
	if excess <= 0 {
		return 0, nil
	}
	res, err := s.db.ExecContext(ctx, `
DELETE FROM events
WHERE seq IN (
    SELECT seq FROM events WHERE session_id = ? ORDER BY seq ASC LIMIT ?
);`, sessionID, excess)
	if err != nil {
		return 0, fmt.Errorf("prune session events: %w", err)
	}
	n, _ := res.RowsAffected()
	return int(n), nil
}

func extractCompactableChunk(evType, payload string) (kind string, text string, obj map[string]any, ok bool) {
	if evType != "session.update" {
		return "", "", nil, false
	}
	var m map[string]any
	if err := json.Unmarshal([]byte(payload), &m); err != nil {
		return "", "", nil, false
	}
	k, _ := m["kind"].(string)
	if k != "message_chunk" && k != "thought_chunk" && k != "user_message_chunk" {
		return "", "", nil, false
	}
	if t, exists := m["text"].(string); exists {
		return k, t, m, true
	}
	if d, exists := m["delta"].(string); exists {
		return k, d, m, true
	}
	return "", "", nil, false
}
