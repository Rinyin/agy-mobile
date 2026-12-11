package store

import "time"

const (
	minGenerationDuration = 150 * time.Millisecond
	maxChunkIdleGap       = 2 * time.Second
)

// GenerationTiming accumulates contiguous ACP chunk intervals outside known
// waits. Its caller serializes observations.
type GenerationTiming struct {
	firstChunk  time.Time
	lastChunk   time.Time
	burstAnchor time.Time
	waits       map[string]struct{}
	active      time.Duration
}

func (g *GenerationTiming) FirstChunkAt() time.Time {
	return g.firstChunk
}

func (g *GenerationTiming) ObserveChunk(at time.Time) {
	if at.IsZero() || at.Before(g.lastChunk) {
		return
	}
	if g.firstChunk.IsZero() {
		g.firstChunk = at
	}
	g.lastChunk = at
	if len(g.waits) > 0 {
		g.burstAnchor = time.Time{}
		return
	}
	if !g.burstAnchor.IsZero() {
		if delta := at.Sub(g.burstAnchor); delta > 0 && delta <= maxChunkIdleGap {
			g.active += delta
		}
	}
	g.burstAnchor = at
}

// SetWaiting tracks blocking sources independently; chunks restart the burst
// only after all waits clear.
func (g *GenerationTiming) SetWaiting(source string, waiting bool, at time.Time) {
	if waiting {
		if g.waits == nil {
			g.waits = make(map[string]struct{})
		}
		g.waits[source] = struct{}{}
		g.burstAnchor = time.Time{}
		return
	}
	delete(g.waits, source)
}

func (g *GenerationTiming) GenerationMillis() int64 {
	if g.active < minGenerationDuration {
		return 0
	}
	return g.active.Milliseconds()
}
