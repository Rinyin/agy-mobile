package store

import (
	"math"

	"agy-bridge/internal/acp"
)

// TurnMetrics captures per-turn TPS, TTFT, duration, and cache hit statistics
// derived purely from official ACP `session/prompt` result.usage + turn timestamps.
type TurnMetrics struct {
	DurationMs          int64   `json:"duration_ms"`
	TTFTMs              int64   `json:"ttft_ms"`
	GenerationMs        int64   `json:"generation_ms"`
	InputTokens         int64   `json:"input_tokens"`
	OutputTokens        int64   `json:"output_tokens"`
	ThoughtTokens       int64   `json:"thought_tokens"`
	CachedReadTokens    int64   `json:"cached_read_tokens"`
	CachedWriteTokens   int64   `json:"cached_write_tokens"`
	UncachedInputTokens int64   `json:"uncached_input_tokens"`
	TotalTokens         int64   `json:"total_tokens"`
	TPS                 float64 `json:"tps"`
	GenerationTPS       float64 `json:"generation_tps"`
	CacheHitPercent     float64 `json:"cache_hit_percent"`
	CacheSavedTokens    int64   `json:"cache_saved_tokens"`
}

// SessionMetrics accumulates cumulative token, timing, TPS, and cache statistics across turns.
type SessionMetrics struct {
	TurnCount                int64   `json:"turn_count"`
	TotalInputTokens         int64   `json:"total_input_tokens"`
	TotalOutputTokens        int64   `json:"total_output_tokens"`
	TotalThoughtTokens       int64   `json:"total_thought_tokens"`
	TotalCachedReadTokens    int64   `json:"total_cached_read_tokens"`
	TotalCachedWriteTokens   int64   `json:"total_cached_write_tokens"`
	TotalUncachedInputTokens int64   `json:"total_uncached_input_tokens"`
	TotalTokens              int64   `json:"total_tokens"`
	TotalDurationMs          int64   `json:"total_duration_ms"`
	TotalGenerationMs        int64   `json:"total_generation_ms"`
	LastTPS                  float64 `json:"last_tps"`
	LastGenerationTPS        float64 `json:"last_generation_tps"`
	AvgTPS                   float64 `json:"avg_tps"`
	AvgGenerationTPS         float64 `json:"avg_generation_tps"`
	LastTTFTMs               int64   `json:"last_ttft_ms"`
	LastCacheHitPercent      float64 `json:"last_cache_hit_percent"`
	CacheHitPercent          float64 `json:"cache_hit_percent"`
}

// ComputeTurnMetrics computes per-turn TPS, generation TPS, TTFT, and cache hit metrics
// supporting both Gemini-style usage (input_tokens includes cached_read_tokens) and
// Anthropic-style usage (input_tokens excludes cached_read_tokens and cached_write_tokens).
func ComputeTurnMetrics(usage *acp.PromptUsage, durationMs, ttftMs int64) TurnMetrics {
	if durationMs < 0 {
		durationMs = 0
	}
	if ttftMs < 0 {
		ttftMs = 0
	}
	if durationMs > 0 && ttftMs > durationMs {
		ttftMs = durationMs
	}

	var generationMs int64
	if ttftMs > 0 && durationMs > ttftMs {
		generationMs = durationMs - ttftMs
	} else if ttftMs == 0 {
		generationMs = durationMs
	}

	var input, output, thought, cachedRead, cachedWrite, total int64
	if usage != nil {
		input = clampNonNegative(usage.InputTokens)
		output = clampNonNegative(usage.OutputTokens)
		thought = clampNonNegative(usage.ThoughtTokens)
		cachedRead = clampNonNegative(usage.CachedReadTokens)
		cachedWrite = clampNonNegative(usage.CachedWriteTokens)
		total = clampNonNegative(usage.TotalTokens)
	}

	// Exact Cache Calculation Rule:
	// - Gemini-style: input_tokens includes cached_read_tokens (and input + output >= total - 4).
	// - Anthropic-style: input_tokens excludes cached_read_tokens and cached_write_tokens.
	var (
		promptTotal   int64
		uncachedInput int64
	)
	if cachedRead > 0 && cachedRead <= input && (total == 0 || input+output >= total-4) {
		promptTotal = input
		uncachedInput = input - cachedRead
	} else {
		promptTotal = input + cachedRead + cachedWrite
		uncachedInput = input
	}

	var cacheHitPct float64
	if promptTotal > 0 && cachedRead > 0 {
		cacheHitPct = round1(clampFloat(float64(cachedRead)/float64(promptTotal)*100.0, 0, 100))
	}

	generatedTokens := output
	if thought > generatedTokens {
		generatedTokens = thought
	}

	var tps float64
	if durationMs > 0 && generatedTokens > 0 {
		tps = round2(float64(generatedTokens) / (float64(durationMs) / 1000.0))
	}
	genTPS := tps
	if generationMs > 0 && generatedTokens > 0 {
		genTPS = round2(float64(generatedTokens) / (float64(generationMs) / 1000.0))
	}

	return TurnMetrics{
		DurationMs:          durationMs,
		TTFTMs:              ttftMs,
		GenerationMs:        generationMs,
		InputTokens:         input,
		OutputTokens:        output,
		ThoughtTokens:       thought,
		CachedReadTokens:    cachedRead,
		CachedWriteTokens:   cachedWrite,
		UncachedInputTokens: uncachedInput,
		TotalTokens:         total,
		TPS:                 tps,
		GenerationTPS:       genTPS,
		CacheHitPercent:     cacheHitPct,
		CacheSavedTokens:    cachedRead,
	}
}

// AccumulateSessionMetrics merges a single completed turn's TurnMetrics into cumulative SessionMetrics.
func AccumulateSessionMetrics(cur *SessionMetrics, tm TurnMetrics) SessionMetrics {
	var out SessionMetrics
	if cur != nil {
		out = *cur
	}
	out.TurnCount++
	out.TotalInputTokens += tm.InputTokens
	out.TotalOutputTokens += tm.OutputTokens
	out.TotalThoughtTokens += tm.ThoughtTokens
	out.TotalCachedReadTokens += tm.CachedReadTokens
	out.TotalCachedWriteTokens += tm.CachedWriteTokens
	out.TotalUncachedInputTokens += tm.UncachedInputTokens
	out.TotalTokens += tm.TotalTokens
	out.TotalDurationMs += tm.DurationMs
	out.TotalGenerationMs += tm.GenerationMs

	out.LastTPS = tm.TPS
	out.LastGenerationTPS = tm.GenerationTPS
	out.LastTTFTMs = tm.TTFTMs
	out.LastCacheHitPercent = tm.CacheHitPercent

	cumGenerated := out.TotalOutputTokens
	if out.TotalThoughtTokens > cumGenerated {
		cumGenerated = out.TotalThoughtTokens
	}
	if out.TotalDurationMs > 0 && cumGenerated > 0 {
		out.AvgTPS = round2(float64(cumGenerated) / (float64(out.TotalDurationMs) / 1000.0))
	}
	if out.TotalGenerationMs > 0 && cumGenerated > 0 {
		out.AvgGenerationTPS = round2(float64(cumGenerated) / (float64(out.TotalGenerationMs) / 1000.0))
	} else {
		out.AvgGenerationTPS = out.AvgTPS
	}

	// Cumulative cache hit rate consistent across Gemini-style and Anthropic-style usage.
	var cumPromptTotal int64
	if out.TotalCachedReadTokens > 0 && out.TotalInputTokens >= out.TotalUncachedInputTokens+out.TotalCachedReadTokens {
		cumPromptTotal = out.TotalInputTokens
	} else {
		cumPromptTotal = out.TotalUncachedInputTokens + out.TotalCachedReadTokens + out.TotalCachedWriteTokens
	}
	if cumPromptTotal > 0 && out.TotalCachedReadTokens > 0 {
		out.CacheHitPercent = round1(clampFloat(float64(out.TotalCachedReadTokens)/float64(cumPromptTotal)*100.0, 0, 100))
	} else {
		out.CacheHitPercent = 0
	}

	return out
}

func clampNonNegative(v int64) int64 {
	if v < 0 {
		return 0
	}
	return v
}

func clampFloat(v, minVal, maxVal float64) float64 {
	if v < minVal {
		return minVal
	}
	if v > maxVal {
		return maxVal
	}
	return v
}

func round1(v float64) float64 {
	return math.Round(v*10) / 10
}

func round2(v float64) float64 {
	return math.Round(v*100) / 100
}
