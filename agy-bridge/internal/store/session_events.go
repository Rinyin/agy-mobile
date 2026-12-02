package store

import "context"

// CreateSessionWithEvent stores a session together with its event for remote clients.
func (s *Store) CreateSessionWithEvent(ctx context.Context, sess Session) (Event, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Event{}, err
	}
	defer tx.Rollback()
	if err := upsertSession(ctx, tx, sess); err != nil {
		return Event{}, err
	}
	ev, err := appendEvent(ctx, tx, sess.SessionID, "session.created", map[string]any{"session": sess})
	if err != nil {
		return Event{}, err
	}
	if err := tx.Commit(); err != nil {
		return Event{}, err
	}
	return ev, nil
}
