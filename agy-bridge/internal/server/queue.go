package server

import (
	"sync"
	"time"

	"agy-bridge/internal/acp"
)

// QueuedPromptSummary is the JSON-serializable summary of a queued mid-run interjection.
type QueuedPromptSummary struct {
	QueueID     string           `json:"queue_id"`
	SessionID   string           `json:"session_id"`
	Text        string           `json:"text"`
	Attachments []map[string]any `json:"attachments,omitempty"`
	Position    int              `json:"position"`
	CreatedAt   string           `json:"created_at"`
}

type queuedPromptEntry struct {
	QueueID       string
	SessionID     string
	Text          string
	AttachmentIDs []string
	Attachments   []map[string]any
	Blocks        []acp.PromptBlock
	CreatedAt     string
}

type promptQueue struct {
	mu        sync.Mutex
	bySession map[string][]*queuedPromptEntry
}

func newPromptQueue() *promptQueue {
	return &promptQueue{
		bySession: make(map[string][]*queuedPromptEntry),
	}
}

func promptBlocksBytes(blocks []acp.PromptBlock) int64 {
	var total int64
	for _, b := range blocks {
		total += int64(len(b.Text)) + int64(len(b.Data))
		if b.Resource != nil {
			total += int64(len(b.Resource.Text)) + int64(len(b.Resource.URI))
		}
	}
	return total
}

func (q *promptQueue) Enqueue(entry *queuedPromptEntry) int {
	if entry.CreatedAt == "" {
		entry.CreatedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	list := append(q.bySession[entry.SessionID], entry)
	q.bySession[entry.SessionID] = list
	return len(list)
}

func (q *promptQueue) EnqueueWithBudget(entry *queuedPromptEntry, maxBytes int64) (int, bool) {
	if entry.CreatedAt == "" {
		entry.CreatedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	if maxBytes > 0 {
		var cur int64
		for _, item := range q.bySession[entry.SessionID] {
			cur += promptBlocksBytes(item.Blocks)
		}
		if cur+promptBlocksBytes(entry.Blocks) > maxBytes {
			return 0, false
		}
	}
	list := append(q.bySession[entry.SessionID], entry)
	q.bySession[entry.SessionID] = list
	return len(list), true
}

func (q *promptQueue) Prepend(entry *queuedPromptEntry) int {
	if entry == nil {
		return 0
	}
	if entry.CreatedAt == "" {
		entry.CreatedAt = time.Now().UTC().Format(time.RFC3339Nano)
	}
	q.mu.Lock()
	defer q.mu.Unlock()
	existing := q.bySession[entry.SessionID]
	list := make([]*queuedPromptEntry, 0, len(existing)+1)
	list = append(list, entry)
	list = append(list, existing...)
	q.bySession[entry.SessionID] = list
	return len(list)
}

func (q *promptQueue) Dequeue(sessionID string) (*queuedPromptEntry, bool) {
	q.mu.Lock()
	defer q.mu.Unlock()
	list := q.bySession[sessionID]
	if len(list) == 0 {
		return nil, false
	}
	head := list[0]
	if len(list) == 1 {
		delete(q.bySession, sessionID)
	} else {
		q.bySession[sessionID] = list[1:]
	}
	return head, true
}

func (q *promptQueue) Cancel(sessionID, queueID string) (*queuedPromptEntry, bool) {
	q.mu.Lock()
	defer q.mu.Unlock()
	list := q.bySession[sessionID]
	for i, item := range list {
		if item.QueueID == queueID {
			if len(list) == 1 {
				delete(q.bySession, sessionID)
			} else {
				q.bySession[sessionID] = append(list[:i], list[i+1:]...)
			}
			return item, true
		}
	}
	return nil, false
}

func (q *promptQueue) ClearSession(sessionID string) []*queuedPromptEntry {
	q.mu.Lock()
	defer q.mu.Unlock()
	list := q.bySession[sessionID]
	delete(q.bySession, sessionID)
	return list
}

func (q *promptQueue) Len(sessionID string) int {
	q.mu.Lock()
	defer q.mu.Unlock()
	return len(q.bySession[sessionID])
}

func (q *promptQueue) List(sessionID string) []QueuedPromptSummary {
	q.mu.Lock()
	defer q.mu.Unlock()
	list := q.bySession[sessionID]
	out := make([]QueuedPromptSummary, 0, len(list))
	for i, item := range list {
		out = append(out, QueuedPromptSummary{
			QueueID:     item.QueueID,
			SessionID:   item.SessionID,
			Text:        item.Text,
			Attachments: item.Attachments,
			Position:    i + 1,
			CreatedAt:   item.CreatedAt,
		})
	}
	return out
}

func (q *promptQueue) ListAll() []QueuedPromptSummary {
	q.mu.Lock()
	defer q.mu.Unlock()
	out := make([]QueuedPromptSummary, 0)
	for _, list := range q.bySession {
		for i, item := range list {
			out = append(out, QueuedPromptSummary{
				QueueID:     item.QueueID,
				SessionID:   item.SessionID,
				Text:        item.Text,
				Attachments: item.Attachments,
				Position:    i + 1,
				CreatedAt:   item.CreatedAt,
			})
		}
	}
	return out
}
