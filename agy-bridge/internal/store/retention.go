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
	DefaultMaxEventsPerSession   = 50000
	DefaultRetentionInterval     = time.Hour
	DefaultRetentionInitialDelay = 60 * time.Second
	DefaultCompactMinAge         = 7 * 24 * time.Hour
	DefaultAttachmentTTL         = 7 * 24 * time.Hour
)

// RetentionOptions configures the background database and attachment cleanup worker.
type RetentionOptions struct {
	Interval            time.Duration
	InitialDelay        time.Duration // 0 uses DefaultRetentionInitialDelay; < 0 runs immediately
	CompactMinAge       time.Duration // 0 uses DefaultCompactMinAge; < 0 disables age guard
	AttachmentTTL       time.Duration
	MaxEventsPerSession int
	UploadDir           string
	Logger              *slog.Logger
	OnTick              func(ctx context.Context)
}

// StartRetentionWorker launches a background goroutine that periodically cleans expired attachments,
// compacts aged idle session chunk events, and prunes sessions exceeding MaxEventsPerSession.
// The initial sweep is deferred by InitialDelay (default 60s) so daemon startup stays responsive.
func (s *Store) StartRetentionWorker(ctx context.Context, opts RetentionOptions) {
	if opts.Interval <= 0 {
		opts.Interval = DefaultRetentionInterval
	}
	initialDelay := opts.InitialDelay
	if initialDelay == 0 {
		initialDelay = DefaultRetentionInitialDelay
	}
	if opts.CompactMinAge == 0 {
		opts.CompactMinAge = DefaultCompactMinAge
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
		if initialDelay > 0 {
			timer := time.NewTimer(initialDelay)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-timer.C:
			}
		} else if ctx.Err() != nil {
			return
		}

		ticker := time.NewTicker(opts.Interval)
		defer ticker.Stop()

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

	if opts.OnTick != nil {
		opts.OnTick(passCtx)
	}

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

	var compactCutoff time.Time
	if opts.CompactMinAge > 0 {
		compactCutoff = time.Now().UTC().Add(-opts.CompactMinAge)
	}

	for _, sess := range sessions {
		if passCtx.Err() != nil {
			return
		}
		eligibleAge := compactCutoff.IsZero() || (!sess.UpdatedAt.IsZero() && sess.UpdatedAt.Before(compactCutoff))
		if eligibleAge && (sess.Status == StatusIdle || sess.Status == StatusError) {
			if merged, err := s.compactSessionChunks(passCtx, sess.SessionID, true); err != nil {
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
	var firstErr error
	for _, item := range expired {
		if item.diskPath != "" {
			if err := os.Remove(item.diskPath); err != nil && !errors.Is(err, os.ErrNotExist) {
				if firstErr == nil {
					firstErr = fmt.Errorf("remove expired attachment file %s: %w", item.diskPath, err)
				}
				continue
			}
		}
		if _, err := s.db.ExecContext(ctx, `DELETE FROM attachments WHERE attachment_id = ?;`, item.id); err != nil {
			if firstErr == nil {
				firstErr = fmt.Errorf("delete expired attachment row %s: %w", item.id, err)
			}
			continue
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

	return removed, firstErr
}

// CompactSessionChunks merges consecutive chunk session.update events into the last event of each run,
// verifying idle/error session status inside the write transaction and preserving any branch/rewind anchor seqs.
// Returns the number of redundant fragment rows removed.
func (s *Store) CompactSessionChunks(ctx context.Context, sessionID string) (int, error) {
	return s.compactSessionChunks(ctx, sessionID, false)
}

func (s *Store) compactSessionChunks(ctx context.Context, sessionID string, preserveUserChunks bool) (int, error) {
	rdb := s.readDB()
	protectedSeqs := make(map[int64]bool)
	var maxProtectedSeq int64
	if bRows, bErr := rdb.QueryContext(ctx,
		`SELECT DISTINCT branch_from_seq FROM sessions WHERE parent_session_id = ? AND branch_from_seq > 0;`,
		sessionID,
	); bErr == nil {
		for bRows.Next() {
			var seq int64
			if bRows.Scan(&seq) == nil && seq > 0 {
				protectedSeqs[seq] = true
				if seq > maxProtectedSeq {
					maxProtectedSeq = seq
				}
			}
		}
		_ = bRows.Close()
	}
	var lastReadSeq int64
	if err := rdb.QueryRowContext(ctx, `SELECT last_read_seq FROM sessions WHERE session_id = ?;`, sessionID).Scan(&lastReadSeq); err == nil && lastReadSeq > 0 {
		protectedSeqs[lastReadSeq] = true
	}

	rows, err := rdb.QueryContext(ctx,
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
		if r.seq <= maxProtectedSeq && protectedSeqs[r.seq] {
			flushRun()
			continue
		}
		kind, text, obj, ok := extractCompactableChunk(r.evType, r.payload)
		if !ok || (preserveUserChunks && kind == "user_message_chunk") {
			flushRun()
			continue
		}
		if protectedSeqs[r.seq] {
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

	var curStatus string
	if err := tx.QueryRowContext(ctx, `SELECT status FROM sessions WHERE session_id = ?;`, sessionID).Scan(&curStatus); err == nil {
		if curStatus != StatusIdle && curStatus != StatusError {
			return 0, nil
		}
	}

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
