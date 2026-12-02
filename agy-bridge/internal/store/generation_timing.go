package store

import "time"

// GenerationTiming measures the observed interval between ACP chunks, with
// known tool and permission waits removed. Its caller serializes observations.
type GenerationTiming struct {
	firstChunk        time.Time
	lastChunk         time.Time
	waitSince         time.Time
	waits             map[string]struct{}
	paused            time.Duration
	pausedAtLastChunk time.Duration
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
	g.pausedAtLastChunk = g.paused + g.currentPause(at)
}

// SetWaiting tracks each blocking source independently so overlapping waits
// contribute only once to the excluded interval.
func (g *GenerationTiming) SetWaiting(source string, waiting bool, at time.Time) {
	if waiting {
		if len(g.waits) == 0 {
			g.waitSince = at
		}
		if g.waits == nil {
			g.waits = make(map[string]struct{})
		}
		g.waits[source] = struct{}{}
		return
	}
	if _, exists := g.waits[source]; !exists {
		return
	}
	delete(g.waits, source)
	if len(g.waits) == 0 {
		g.paused += g.currentPause(at)
		g.waitSince = time.Time{}
	}
}

func (g *GenerationTiming) currentPause(at time.Time) time.Duration {
	if g.waitSince.IsZero() || g.firstChunk.IsZero() {
		return 0
	}
	start := g.waitSince
	if g.firstChunk.After(start) {
		start = g.firstChunk
	}
	return max(0, at.Sub(start))
}

func (g *GenerationTiming) GenerationMillis() int64 {
	elapsed := g.lastChunk.Sub(g.firstChunk) - g.pausedAtLastChunk
	if elapsed <= 0 {
		return 0
	}
	return max(1, elapsed.Milliseconds())
}
