package store

import "context"

// A lost session/new response cannot prove that upstream history is empty.
// Persist the conservative discovery fence across bridge restarts.
func (s *Store) RecordACPDiscoveryQuarantine(ctx context.Context, pool string) error {
	if s == nil || s.db == nil {
		return nil
	}
	_, err := s.db.ExecContext(ctx, `INSERT OR IGNORE INTO acp_discovery_quarantine(pool) VALUES (?);`, pool)
	return err
}

func (s *Store) ClearACPDiscoveryQuarantine(ctx context.Context, pool string) error {
	if s == nil || s.db == nil {
		return nil
	}
	_, err := s.db.ExecContext(ctx, `DELETE FROM acp_discovery_quarantine WHERE pool = ?;`, pool)
	return err
}

func (s *Store) ListACPDiscoveryQuarantines(ctx context.Context) ([]string, error) {
	if s == nil || s.db == nil {
		return nil, nil
	}
	rows, err := s.db.QueryContext(ctx, `SELECT pool FROM acp_discovery_quarantine ORDER BY pool;`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var pool string
		if err := rows.Scan(&pool); err != nil {
			return nil, err
		}
		out = append(out, pool)
	}
	return out, rows.Err()
}
