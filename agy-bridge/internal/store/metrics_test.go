package store

import (
	"context"
	"database/sql"
	"fmt"
	"path/filepath"
	"testing"
	"time"

	_ "modernc.org/sqlite"

	"agy-bridge/internal/acp"
)

func TestComputeTurnMetrics_GeminiAndAnthropicCacheMath(t *testing.T) {
	// 1. Gemini-style usage (input_tokens includes cached_read_tokens) matching #61 contract example.
	gem := ComputeTurnMetrics(&acp.PromptUsage{
		InputTokens:       11250,
		OutputTokens:      320,
		ThoughtTokens:     90,
		CachedReadTokens:  9200,
		CachedWriteTokens: 1100,
		TotalTokens:       11570,
	}, 2450, 420)

	if gem.DurationMs != 2450 || gem.TTFTMs != 420 || gem.GenerationMs != 2030 {
		t.Fatalf("unexpected timing: %+v", gem)
	}
	if gem.UncachedInputTokens != 2050 || gem.CacheSavedTokens != 9200 || gem.CacheHitPercent != 81.8 {
		t.Fatalf("unexpected Gemini cache metrics: %+v", gem)
	}
	if gem.TPS != 130.61 || gem.GenerationTPS != 157.64 {
		t.Fatalf("unexpected Gemini TPS: %+v", gem)
	}

	// 2. Anthropic-style usage (input_tokens excludes cached_read_tokens and cached_write_tokens).
	anth := ComputeTurnMetrics(&acp.PromptUsage{
		InputTokens:       2050,
		OutputTokens:      320,
		ThoughtTokens:     0,
		CachedReadTokens:  9200,
		CachedWriteTokens: 1100,
		TotalTokens:       12670,
	}, 2000, 500)

	if anth.UncachedInputTokens != 2050 || anth.CacheSavedTokens != 9200 || anth.CacheHitPercent != 74.5 {
		t.Fatalf("unexpected Anthropic cache metrics: %+v", anth)
	}
	if anth.GenerationMs != 1500 || anth.TPS != 160 || anth.GenerationTPS != 213.33 {
		t.Fatalf("unexpected Anthropic TPS: %+v", anth)
	}

	// 3. Thought-only turn uses max(output_tokens, thought_tokens).
	thoughtOnly := ComputeTurnMetrics(&acp.PromptUsage{
		InputTokens:   500,
		OutputTokens:  0,
		ThoughtTokens: 200,
		TotalTokens:   700,
	}, 1000, 0)
	if thoughtOnly.TPS != 200 || thoughtOnly.GenerationTPS != 200 || thoughtOnly.CacheHitPercent != 0 {
		t.Fatalf("unexpected thought-only metrics: %+v", thoughtOnly)
	}

	// 4. Nil usage & zero duration produce clean zeros without NaN/Inf.
	zero := ComputeTurnMetrics(nil, 0, 0)
	if zero.TPS != 0 || zero.GenerationTPS != 0 || zero.CacheHitPercent != 0 {
		t.Fatalf("unexpected zero metrics: %+v", zero)
	}
}

func TestMetricsGeneratedTokenAccounting(t *testing.T) {
	for _, tt := range []struct {
		name      string
		usage     acp.PromptUsage
		generated int64
		prompt    int64
		uncached  int64
		cacheHit  float64
	}{
		{
			name: "Gemini inclusive output and cache",
			usage: acp.PromptUsage{
				InputTokens: 11250, OutputTokens: 33, ThoughtTokens: 31,
				CachedReadTokens: 9200, CachedWriteTokens: 1100, TotalTokens: 11283,
			},
			generated: 33, prompt: 11250, uncached: 2050, cacheHit: 81.8,
		},
		{
			name: "Gemini disjoint output and inclusive cache",
			usage: acp.PromptUsage{
				InputTokens: 11250, OutputTokens: 33, ThoughtTokens: 31,
				CachedReadTokens: 9200, CachedWriteTokens: 1100, TotalTokens: 11314,
			},
			generated: 64, prompt: 11250, uncached: 2050, cacheHit: 81.8,
		},
		{
			name: "Gemini disjoint total within tolerance",
			usage: acp.PromptUsage{
				InputTokens: 11250, OutputTokens: 33, ThoughtTokens: 31,
				CachedReadTokens: 9200, CachedWriteTokens: 1100, TotalTokens: 11310,
			},
			generated: 64, prompt: 11250, uncached: 2050, cacheHit: 81.8,
		},
		{
			name: "Gemini missing total",
			usage: acp.PromptUsage{
				InputTokens: 11250, OutputTokens: 33, ThoughtTokens: 31, CachedReadTokens: 9200,
			},
			generated: 33, prompt: 11250, uncached: 2050, cacheHit: 81.8,
		},
		{
			name: "Anthropic inclusive output and separate cache",
			usage: acp.PromptUsage{
				InputTokens: 2050, OutputTokens: 33, ThoughtTokens: 31,
				CachedReadTokens: 9200, CachedWriteTokens: 1100, TotalTokens: 12383,
			},
			generated: 33, prompt: 12350, uncached: 2050, cacheHit: 74.5,
		},
		{
			name: "Anthropic disjoint output and separate cache",
			usage: acp.PromptUsage{
				InputTokens: 2050, OutputTokens: 33, ThoughtTokens: 31,
				CachedReadTokens: 9200, CachedWriteTokens: 1100, TotalTokens: 12414,
			},
			generated: 64, prompt: 12350, uncached: 2050, cacheHit: 74.5,
		},
		{
			name: "Anthropic inclusive output with small separate cache",
			usage: acp.PromptUsage{
				InputTokens: 1000, OutputTokens: 33, ThoughtTokens: 31,
				CachedReadTokens: 100, CachedWriteTokens: 50, TotalTokens: 1183,
			},
			generated: 33, prompt: 1150, uncached: 1000, cacheHit: 8.7,
		},
		{
			name: "Anthropic disjoint output with small separate cache",
			usage: acp.PromptUsage{
				InputTokens: 1000, OutputTokens: 33, ThoughtTokens: 31,
				CachedReadTokens: 100, CachedWriteTokens: 50, TotalTokens: 1214,
			},
			generated: 64, prompt: 1150, uncached: 1000, cacheHit: 8.7,
		},
	} {
		t.Run(tt.name, func(t *testing.T) {
			turn := ComputeTurnMetricsWithGeneration(&tt.usage, 1000, 100, 500)
			if turn.TPS != float64(tt.generated) || turn.GenerationTPS != float64(2*tt.generated) ||
				turn.UncachedInputTokens != tt.uncached || turn.CacheHitPercent != tt.cacheHit {
				t.Fatalf("unexpected turn metrics: %+v", turn)
			}
			first := AccumulateSessionMetrics(nil, turn)
			session := AccumulateSessionMetrics(&first, turn)
			if session.AvgTPS != turn.TPS || session.AvgGenerationTPS != turn.GenerationTPS ||
				session.CacheHitPercent != tt.cacheHit || session.Samples.OverallTokens != 2*tt.generated ||
				session.Samples.GenerationTokens != 2*tt.generated || session.Samples.PromptTokens != 2*tt.prompt {
				t.Fatalf("unexpected accumulated metrics: %+v samples=%+v", session, session.Samples)
			}
			legacy := SessionMetrics{
				TotalInputTokens: tt.usage.InputTokens, TotalOutputTokens: tt.usage.OutputTokens,
				TotalThoughtTokens: tt.usage.ThoughtTokens, TotalTokens: tt.usage.TotalTokens,
				TotalCachedReadTokens: tt.usage.CachedReadTokens, TotalCachedWriteTokens: tt.usage.CachedWriteTokens,
				TotalDurationMs: 1000, TotalGenerationMs: 500,
			}
			want := SessionMetricSamples{
				OverallTokens: tt.generated, OverallMs: 1000,
				GenerationTokens: tt.generated, GenerationMs: 500, PromptTokens: tt.prompt,
			}
			if samples := legacy.metricSamples(); samples != want {
				t.Fatalf("legacy samples = %+v, want %+v", samples, want)
			}
		})
	}
}

func TestMetricsMinimumGenerationDuration(t *testing.T) {
	for _, tt := range []struct {
		ms  int64
		tps float64
	}{
		{ms: 0}, {ms: 1}, {ms: 149}, {ms: 150, tps: 666.67}, {ms: 151, tps: 662.25},
	} {
		t.Run(fmt.Sprintf("%dms", tt.ms), func(t *testing.T) {
			turn := ComputeTurnMetricsWithGeneration(&acp.PromptUsage{OutputTokens: 100}, 1000, 0, tt.ms)
			if turn.GenerationMs != tt.ms || turn.GenerationTPS != tt.tps || turn.TPS != 100 {
				t.Fatalf("unexpected generation metrics: %+v", turn)
			}
			session := AccumulateSessionMetrics(nil, turn)
			if session.AvgGenerationTPS != tt.tps {
				t.Fatalf("average generation TPS = %v, want %v", session.AvgGenerationTPS, tt.tps)
			}
			if tt.tps == 0 {
				if session.Samples.GenerationTokens != 0 || session.Samples.GenerationMs != 0 {
					t.Fatalf("short generation was sampled: %+v", session.Samples)
				}
				measured := ComputeTurnMetricsWithGeneration(&acp.PromptUsage{OutputTokens: 100}, 1000, 0, 1000)
				session = AccumulateSessionMetrics(&session, measured)
				if session.AvgGenerationTPS != 100 || session.Samples.GenerationTokens != 100 || session.Samples.GenerationMs != 1000 {
					t.Fatalf("short generation affected the measured average: %+v", session)
				}
			} else if session.Samples.GenerationTokens != 100 || session.Samples.GenerationMs != tt.ms {
				t.Fatalf("measured generation missing from samples: %+v", session.Samples)
			}
		})
	}
}

func TestAccumulateSessionMetricsPairsMeasuredTokensAndDurations(t *testing.T) {
	output := ComputeTurnMetricsWithGeneration(&acp.PromptUsage{OutputTokens: 100}, 1000, 0, 1000)
	thought := ComputeTurnMetricsWithGeneration(&acp.PromptUsage{ThoughtTokens: 100}, 1000, 1000, 0)
	unknown := ComputeTurnMetricsWithGeneration(nil, 9000, 2000, 6000)
	measured := AccumulateSessionMetrics(nil, output)
	measured = AccumulateSessionMetrics(&measured, thought)
	result := AccumulateSessionMetrics(&measured, unknown)

	if thought.GenerationTPS != 0 || result.TurnCount != 3 || result.TotalDurationMs != 11000 ||
		result.AvgTPS != 100 || result.AvgGenerationTPS != 100 || result.LastTPS != 100 {
		t.Fatalf("unknown usage and unmeasured generation must not affect sampled rates: %+v", result)
	}
	want := SessionMetricSamples{OverallTokens: 200, OverallMs: 2000, GenerationTokens: 100, GenerationMs: 1000}
	if result.Samples == nil || *result.Samples != want {
		t.Fatalf("samples = %+v, want %+v", result.Samples, want)
	}
}

func TestAccumulateSessionMetricsNormalizesCachePerTurn(t *testing.T) {
	gemini := ComputeTurnMetrics(&acp.PromptUsage{
		InputTokens: 1000, OutputTokens: 100, CachedReadTokens: 900, CachedWriteTokens: 500, TotalTokens: 1100,
	}, 1000, 0)
	anthropic := ComputeTurnMetrics(&acp.PromptUsage{
		InputTokens: 100, OutputTokens: 100, CachedReadTokens: 100, CachedWriteTokens: 100, TotalTokens: 400,
	}, 1000, 0)
	first := AccumulateSessionMetrics(nil, gemini)
	result := AccumulateSessionMetrics(&first, anthropic)
	if result.CacheHitPercent != 76.9 || result.Samples.PromptTokens != 1300 {
		t.Fatalf("expected 1000 cached tokens out of 1300 prompt tokens, got %+v", result)
	}
}

func TestRecordSessionTurnMetricsReplaysLegacySnapshot(t *testing.T) {
	st, err := Open(filepath.Join(t.TempDir(), "legacy-metrics.db"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = st.Close() })
	ctx := context.Background()
	const id = "legacy-rates"
	now := time.Now()
	if err := st.UpsertSession(ctx, Session{SessionID: id, CreatedAt: now, UpdatedAt: now}); err != nil {
		t.Fatal(err)
	}
	if _, err := st.db.ExecContext(ctx, `UPDATE sessions SET metrics_json = ? WHERE session_id = ?`,
		`{"turn_count":2,"total_output_tokens":100,"total_thought_tokens":100,"total_duration_ms":2000,"total_generation_ms":2000,"avg_tps":50,"avg_generation_tps":50}`, id); err != nil {
		t.Fatal(err)
	}
	for _, metrics := range []TurnMetrics{
		{OutputTokens: 100, DurationMs: 1000, GenerationMs: 1000, TPS: 100, GenerationTPS: 100},
		{ThoughtTokens: 100, DurationMs: 1000, TPS: 100, GenerationTPS: 100},
	} {
		// The attached cumulative data may have been copied from a parent session.
		if _, err := st.AppendEvent(ctx, id, "turn.completed", map[string]any{
			"turn_metrics":    metrics,
			"session_metrics": map[string]int64{"turn_count": 50},
		}); err != nil {
			t.Fatal(err)
		}
	}
	result, err := st.RecordSessionTurnMetrics(ctx, id, ComputeTurnMetrics(&acp.PromptUsage{OutputTokens: 100}, 1000, 0))
	if err != nil {
		t.Fatal(err)
	}
	if result.TurnCount != 3 || result.AvgTPS != 100 || result.AvgGenerationTPS != 100 {
		t.Fatalf("legacy snapshot was not reconstructed from the retained turns: %+v", result)
	}
}

func TestAccumulateSessionMetricsAndSQLiteMigration(t *testing.T) {
	// Accumulate multiple turns and verify cumulative averages & cache hit rate.
	var acc *SessionMetrics
	t1 := ComputeTurnMetrics(&acp.PromptUsage{
		InputTokens:       11250,
		OutputTokens:      320,
		ThoughtTokens:     90,
		CachedReadTokens:  9200,
		CachedWriteTokens: 1100,
		TotalTokens:       11570,
	}, 2450, 420)
	m1 := AccumulateSessionMetrics(acc, t1)
	if m1.TurnCount != 1 || m1.LastTPS != 130.61 || m1.AvgTPS != 130.61 || m1.CacheHitPercent != 81.8 {
		t.Fatalf("unexpected m1: %+v", m1)
	}

	t2 := ComputeTurnMetrics(&acp.PromptUsage{
		InputTokens:      10000,
		OutputTokens:     500,
		ThoughtTokens:    100,
		CachedReadTokens: 7000,
		TotalTokens:      10500,
	}, 2550, 550)
	m2 := AccumulateSessionMetrics(&m1, t2)
	if m2.TurnCount != 2 || m2.TotalInputTokens != 21250 || m2.TotalOutputTokens != 820 || m2.TotalCachedReadTokens != 16200 || m2.TotalUncachedInputTokens != 5050 {
		t.Fatalf("unexpected m2 totals: %+v", m2)
	}
	if m2.TotalDurationMs != 5000 || m2.TotalGenerationMs != 4030 {
		t.Fatalf("unexpected m2 durations: %+v", m2)
	}
	// 820 / 5.0 = 164.00; 820 / 4.03 = 203.47; 16200 / 21250 * 100 = 76.235 -> 76.2
	if m2.AvgTPS != 164 || m2.AvgGenerationTPS != 203.47 || m2.CacheHitPercent != 76.2 {
		t.Fatalf("unexpected m2 rates: %+v", m2)
	}

	// Verify legacy SQLite DB without metrics_json and auto_approve_all migrates cleanly.
	dbPath := filepath.Join(t.TempDir(), "legacy.db")
	rawDB, err := sql.Open("sqlite", dbPath)
	if err != nil {
		t.Fatal(err)
	}
	_, err = rawDB.Exec(`
CREATE TABLE sessions (
    session_id TEXT PRIMARY KEY,
    project_id TEXT NOT NULL,
    cwd TEXT NOT NULL,
    pool TEXT NOT NULL DEFAULT 'standard',
    title TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'idle',
    model TEXT DEFAULT '',
    thinking_level TEXT DEFAULT '',
    mode TEXT DEFAULT '',
    created_at DATETIME NOT NULL,
    updated_at DATETIME NOT NULL
);
INSERT INTO sessions (session_id, project_id, cwd, pool, title, status, created_at, updated_at)
VALUES ('legacy-1', 'p1', '/tmp/p1', 'standard', 'Legacy', 'idle', '2026-12-01T00:00:00Z', '2026-12-01T00:00:00Z');
`)
	_ = rawDB.Close()
	if err != nil {
		t.Fatalf("seed legacy db: %v", err)
	}

	st, err := Open(dbPath)
	if err != nil {
		t.Fatalf("Open migrated db failed: %v", err)
	}
	defer st.Close()

	ctx := context.Background()
	sess, err := st.GetSession(ctx, "legacy-1")
	if err != nil || sess.AutoApproveAll || sess.Metrics != nil {
		t.Fatalf("unexpected migrated legacy row: %+v err=%v", sess, err)
	}

	if err := st.UpdateSessionAutoApproveAll(ctx, "legacy-1", true); err != nil {
		t.Fatalf("UpdateSessionAutoApproveAll failed: %v", err)
	}
	if _, err := st.RecordSessionTurnMetrics(ctx, "legacy-1", t1); err != nil {
		t.Fatalf("RecordSessionTurnMetrics #1 failed: %v", err)
	}
	merged, err := st.RecordSessionTurnMetrics(ctx, "legacy-1", t2)
	if err != nil {
		t.Fatalf("RecordSessionTurnMetrics #2 failed: %v", err)
	}
	if merged.TurnCount != 2 || merged.CacheHitPercent != 76.2 {
		t.Fatalf("unexpected persisted merged metrics: %+v", merged)
	}

	// Background UpsertSession with AutoApproveAll=false must NOT wipe explicit AutoApproveAll=true.
	if err := st.UpsertSession(ctx, Session{
		SessionID: "legacy-1",
		ProjectID: "p1",
		Cwd:       "/tmp/p1",
		Pool:      PoolStandard,
		Title:     "Legacy",
		Status:    StatusIdle,
		UpdatedAt: time.Now().UTC(),
	}); err != nil {
		t.Fatalf("UpsertSession failed: %v", err)
	}

	reloaded, err := st.GetSession(ctx, "legacy-1")
	if err != nil {
		t.Fatalf("GetSession failed: %v", err)
	}
	if !reloaded.AutoApproveAll {
		t.Fatal("expected AutoApproveAll=true preserved across UpsertSession")
	}
	if reloaded.Metrics == nil || reloaded.Metrics.TurnCount != 2 || reloaded.Metrics.AvgTPS != 164 {
		t.Fatalf("expected persisted Metrics preserved across UpsertSession, got %+v", reloaded.Metrics)
	}
}
