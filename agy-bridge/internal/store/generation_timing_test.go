package store

import (
	"testing"
	"time"
)

func TestGenerationTimingExcludesOverlappingWaitsAndResponseTail(t *testing.T) {
	var timing GenerationTiming
	start := time.Unix(5000, 0)
	at := func(ms int64) time.Time { return start.Add(time.Duration(ms) * time.Millisecond) }
	timing.SetWaiting("preflight", true, at(0))
	timing.ObserveChunk(at(20))
	if timing.FirstChunkAt() != at(20) || timing.GenerationMillis() != 0 {
		t.Fatalf("one chunk should report first arrival only")
	}
	timing.SetWaiting("preflight", false, at(30))
	timing.SetWaiting("tool", true, at(40))
	timing.SetWaiting("permission", true, at(50))
	timing.SetWaiting("permission", true, at(60))
	timing.SetWaiting("tool", false, at(950))
	timing.SetWaiting("permission", false, at(960))
	timing.ObserveChunk(at(970))
	timing.SetWaiting("tail", true, at(990))
	timing.SetWaiting("tail", false, at(1100))
	if got := timing.GenerationMillis(); got != 20 {
		t.Fatalf("generation time = %d ms, want 20 ms", got)
	}
}

func TestGenerationTimingClipsOpenWaitToLastChunk(t *testing.T) {
	var timing GenerationTiming
	start := time.Unix(5000, 0)
	timing.ObserveChunk(start)
	timing.SetWaiting("tool", true, start.Add(time.Millisecond))
	timing.ObserveChunk(start.Add(2 * time.Second))
	if got := timing.GenerationMillis(); got != 1 {
		t.Fatalf("generation time = %d ms, want 1 ms", got)
	}
}
