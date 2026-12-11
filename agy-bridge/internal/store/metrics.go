package store

import (
	"math"

	"agy-bridge/internal/acp"
)

const minGenerationMs = 150

// TurnMetrics captures per-turn TPS, TTFT, duration, and cache hit statistics
// derived purely from official ACP `session/prompt` result.usage + turn timestamps.
type TurnMetrics struct {
	HasUsage            *bool   `json:"has_usage,omitempty"`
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
	TurnCount                int64                 `json:"turn_count"`
	TotalInputTokens         int64                 `json:"total_input_tokens"`
	TotalOutputTokens        int64                 `json:"total_output_tokens"`
	TotalThoughtTokens       int64                 `json:"total_thought_tokens"`
	TotalCachedReadTokens    int64                 `json:"total_cached_read_tokens"`
	TotalCachedWriteTokens   int64                 `json:"total_cached_write_tokens"`
	TotalUncachedInputTokens int64                 `json:"total_uncached_input_tokens"`
	TotalTokens              int64                 `json:"total_tokens"`
	TotalDurationMs          int64                 `json:"total_duration_ms"`
	TotalGenerationMs        int64                 `json:"total_generation_ms"`
	LastTPS                  float64               `json:"last_tps"`
	LastGenerationTPS        float64               `json:"last_generation_tps"`
	AvgTPS                   float64               `json:"avg_tps"`
	AvgGenerationTPS         float64               `json:"avg_generation_tps"`
	LastTTFTMs               int64                 `json:"last_ttft_ms"`
	LastCacheHitPercent      float64               `json:"last_cache_hit_percent"`
	CacheHitPercent          float64               `json:"cache_hit_percent"`
	Samples                  *SessionMetricSamples `json:"samples,omitempty"`
}

// SessionMetricSamples pairs each token count with its measured duration and
// retains the per-turn normalized cache denominator for cumulative rates.
type SessionMetricSamples struct {
	OverallTokens    int64 `json:"overall_tokens"`
	OverallMs        int64 `json:"overall_ms"`
	GenerationTokens int64 `json:"generation_tokens"`
	GenerationMs     int64 `json:"generation_ms"`
	PromptTokens     int64 `json:"prompt_tokens"`
}

// ComputeTurnMetrics estimates generation time for historical callers that
// provide overall duration and time to first chunk only.
func ComputeTurnMetrics(usage *acp.PromptUsage, durationMs, ttftMs int64) TurnMetrics {
	generationMs := durationMs - max(0, ttftMs)
	if generationMs <= 0 {
		generationMs = durationMs
	}
	return ComputeTurnMetricsWithGeneration(usage, durationMs, ttftMs, generationMs)
}

// ComputeTurnMetricsWithGeneration uses the observed generation duration.
// A zero generation duration marks an unavailable generation sample.
func ComputeTurnMetricsWithGeneration(usage *acp.PromptUsage, durationMs, ttftMs, generationMs int64) TurnMetrics {
	durationMs = max(0, durationMs)
	ttftMs = min(max(0, ttftMs), durationMs)
	generationMs = min(max(0, generationMs), durationMs)
	hasUsage := usage != nil
	var input, output, thought, cachedRead, cachedWrite, total int64
	if usage != nil {
		input = clampNonNegative(usage.InputTokens)
		output = clampNonNegative(usage.OutputTokens)
		thought = clampNonNegative(usage.ThoughtTokens)
		cachedRead = clampNonNegative(usage.CachedReadTokens)
		cachedWrite = clampNonNegative(usage.CachedWriteTokens)
		total = clampNonNegative(usage.TotalTokens)
	}

	promptTotal, uncachedInput := cachePromptTokens(input, output, thought, cachedRead, cachedWrite, total)
	generatedTokens := generatedTokenCount(promptTotal, output, thought, total)
	var generationTPS float64
	if generationMs >= minGenerationMs {
		generationTPS = tokensPerSecond(generatedTokens, generationMs)
	}

	return TurnMetrics{
		HasUsage:            &hasUsage,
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
		TPS:                 tokensPerSecond(generatedTokens, durationMs),
		GenerationTPS:       generationTPS,
		CacheHitPercent:     cacheHitPercent(cachedRead, promptTotal),
		CacheSavedTokens:    cachedRead,
	}
}

func generatedTokenCount(promptTotal, output, thought, total int64) int64 {
	if total > 0 && output > 0 && thought > 0 && total >= promptTotal+output+thought-4 {
		return output + thought
	}
	return max(output, thought)
}

func cachePromptTokens(input, output, thought, read, write, total int64) (prompt, uncached int64) {
	// Gemini includes cached tokens in input; Anthropic reports cache fields separately.
	withThought := input + output + thought
	if read <= input && (total > 0 && (input+output >= total-4 ||
		thought > 0 && withThought >= total-4 && withThought <= total+4) || total == 0 && read > 0) {
		return input, input - read
	}
	return input + read + write, input
}

func tokensPerSecond(tokens, durationMs int64) float64 {
	if tokens <= 0 || durationMs <= 0 {
		return 0
	}
	return round2(float64(tokens) * 1000.0 / float64(durationMs))
}

func cacheHitPercent(cachedRead, promptTotal int64) float64 {
	if cachedRead <= 0 || promptTotal <= 0 {
		return 0
	}
	return round1(clampFloat(float64(cachedRead)/float64(promptTotal)*100.0, 0, 100))
}

func (tm TurnMetrics) sampledUsage() bool {
	if tm.HasUsage != nil {
		return *tm.HasUsage
	}
	return tm.InputTokens > 0 || tm.OutputTokens > 0 || tm.ThoughtTokens > 0 ||
		tm.CachedReadTokens > 0 || tm.CachedWriteTokens > 0 || tm.TotalTokens > 0
}

func (tm TurnMetrics) sampledGenerationMs() int64 {
	if tm.HasUsage == nil && tm.GenerationMs == 0 && tm.GenerationTPS > 0 {
		// Older bridges used overall time as their per-turn generation fallback.
		return tm.DurationMs
	}
	return tm.GenerationMs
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

	samples := cur.metricSamples()
	if tm.sampledUsage() {
		prompt, _ := cachePromptTokens(tm.InputTokens, tm.OutputTokens, tm.ThoughtTokens, tm.CachedReadTokens, tm.CachedWriteTokens, tm.TotalTokens)
		generated := generatedTokenCount(prompt, tm.OutputTokens, tm.ThoughtTokens, tm.TotalTokens)
		if tm.DurationMs > 0 {
			samples.OverallTokens += generated
			samples.OverallMs += tm.DurationMs
			out.LastTPS = tm.TPS
			out.LastGenerationTPS = tm.GenerationTPS
			out.LastTTFTMs = tm.TTFTMs
		}
		if duration := tm.sampledGenerationMs(); duration >= minGenerationMs {
			samples.GenerationTokens += generated
			samples.GenerationMs += duration
		}
		samples.PromptTokens += prompt
		out.LastCacheHitPercent = tm.CacheHitPercent
	}
	out.Samples = &samples
	out.AvgTPS = tokensPerSecond(samples.OverallTokens, samples.OverallMs)
	out.AvgGenerationTPS = tokensPerSecond(samples.GenerationTokens, samples.GenerationMs)
	out.CacheHitPercent = cacheHitPercent(out.TotalCachedReadTokens, samples.PromptTokens)

	return out
}

// metricSamples recovers an approximate baseline only when a legacy snapshot
// exists without the corresponding turn history.
func (m *SessionMetrics) metricSamples() SessionMetricSamples {
	if m == nil {
		return SessionMetricSamples{}
	}
	if m.Samples != nil {
		return *m.Samples
	}
	prompt, _ := cachePromptTokens(m.TotalInputTokens, m.TotalOutputTokens, m.TotalThoughtTokens, m.TotalCachedReadTokens, m.TotalCachedWriteTokens, m.TotalTokens)
	generated := generatedTokenCount(prompt, m.TotalOutputTokens, m.TotalThoughtTokens, m.TotalTokens)
	generationMs := m.TotalGenerationMs
	if generationMs == 0 && m.AvgGenerationTPS > 0 {
		generationMs = m.TotalDurationMs
	}
	return SessionMetricSamples{
		OverallTokens:    generated,
		OverallMs:        m.TotalDurationMs,
		GenerationTokens: generated,
		GenerationMs:     generationMs,
		PromptTokens:     prompt,
	}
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
