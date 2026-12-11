package store

import (
	"testing"
	"time"
)

func TestGenerationTiming(t *testing.T) {
	type observation struct {
		ms      int64
		source  string
		waiting bool
	}
	for _, tt := range []struct {
		name        string
		observed    []observation
		wantFirstMs int64
		wantMs      int64
	}{
		{
			name: "inter-step TTFT",
			observed: []observation{
				{ms: 0}, {ms: 200},
				{ms: 250, source: "tool", waiting: true}, {ms: 1000, source: "tool"},
				{ms: 1500}, {ms: 1700},
			},
			wantMs: 400,
		},
		{
			name:     "two-second gap included",
			observed: []observation{{ms: 0}, {ms: 2000}, {ms: 2200}},
			wantMs:   2200,
		},
		{
			name:     "long silent gap resets burst",
			observed: []observation{{ms: 0}, {ms: 200}, {ms: 2201}, {ms: 2401}},
			wantMs:   400,
		},
		{
			name: "overlapping waits",
			observed: []observation{
				{ms: 0}, {ms: 200},
				{ms: 220, source: "tool", waiting: true}, {ms: 240, source: "permission", waiting: true},
				{ms: 500, source: "tool"}, {ms: 600}, {ms: 800, source: "permission"},
				{ms: 1200}, {ms: 1400},
			},
			wantMs: 400,
		},
		{
			name: "parked wait survives tool cleanup",
			observed: []observation{
				{ms: 0}, {ms: 200}, {ms: 250, source: "tool", waiting: true},
				{ms: 400, source: "parked", waiting: true}, {ms: 500, source: "tool"},
				{ms: 1000}, {ms: 1500, source: "parked"}, {ms: 1800}, {ms: 2000},
			},
			wantMs: 400,
		},
		{
			name:     "short burst unavailable",
			observed: []observation{{ms: 0}, {ms: 149}},
			wantMs:   0,
		},
		{
			name:     "minimum burst",
			observed: []observation{{ms: 0}, {ms: 150}},
			wantMs:   150,
		},
		{
			name:     "longer burst",
			observed: []observation{{ms: 0}, {ms: 175}},
			wantMs:   175,
		},
		{
			name:     "absent wait removal preserves burst",
			observed: []observation{{ms: 0}, {ms: 100}, {ms: 120, source: "absent"}, {ms: 200}},
			wantMs:   200,
		},
		{
			name: "first chunk observed during preflight wait",
			observed: []observation{
				{ms: 0, source: "preflight", waiting: true}, {ms: 50},
				{ms: 100, source: "preflight"}, {ms: 400}, {ms: 600},
			},
			wantFirstMs: 50,
			wantMs:      200,
		},
		{
			name: "response tail excluded",
			observed: []observation{
				{ms: 0}, {ms: 200}, {ms: 250, source: "tail", waiting: true}, {ms: 1100, source: "tail"},
			},
			wantMs: 200,
		},
	} {
		t.Run(tt.name, func(t *testing.T) {
			var timing GenerationTiming
			start := time.Unix(5000, 0)
			for _, obs := range tt.observed {
				at := start.Add(time.Duration(obs.ms) * time.Millisecond)
				if obs.source == "" {
					timing.ObserveChunk(at)
				} else {
					timing.SetWaiting(obs.source, obs.waiting, at)
				}
			}
			if want := start.Add(time.Duration(tt.wantFirstMs) * time.Millisecond); timing.FirstChunkAt() != want {
				t.Fatalf("first chunk = %v, want %v", timing.FirstChunkAt(), want)
			}
			if got := timing.GenerationMillis(); got != tt.wantMs {
				t.Fatalf("generation = %d ms, want %d ms", got, tt.wantMs)
			}
		})
	}
}

func TestGenerationTimingIgnoresInvalidChunks(t *testing.T) {
	var timing GenerationTiming
	timing.ObserveChunk(time.Time{})
	if !timing.FirstChunkAt().IsZero() || timing.GenerationMillis() != 0 {
		t.Fatal("zero timestamp changed timing")
	}
	start := time.Unix(5000, 0)
	timing.ObserveChunk(start)
	timing.ObserveChunk(start.Add(200 * time.Millisecond))
	timing.ObserveChunk(time.Time{})
	timing.ObserveChunk(start.Add(100 * time.Millisecond))
	timing.ObserveChunk(start.Add(300 * time.Millisecond))
	if timing.FirstChunkAt() != start || timing.GenerationMillis() != 300 {
		t.Fatalf("invalid chunks changed timing: first=%v generation=%d", timing.FirstChunkAt(), timing.GenerationMillis())
	}
}
