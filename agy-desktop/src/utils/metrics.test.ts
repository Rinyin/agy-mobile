import { describe, expect, it } from 'vitest';
import {
  accumulateSessionMetrics,
  calculateCacheStats,
  calculateTps,
  computeTurnMetricsFromUsage,
  estimateStreamingTps,
  formatDurationMs,
  formatPercent1,
  formatTps,
  parseSessionMetrics,
  parseTurnMetrics,
} from './metrics';

describe('TPS & Cache Analytics (#61 exact contract)', () => {
  it('computes Gemini-style cache stats when input_tokens includes cached_read_tokens', () => {
    const res = calculateCacheStats({
      input_tokens: 11_250,
      output_tokens: 320,
      cached_read_tokens: 9_200,
      cached_write_tokens: 1_100,
      total_tokens: 11_570,
    });
    expect(res.prompt_total).toBe(11_250);
    expect(res.uncached_input_tokens).toBe(2_050);
    expect(res.cache_hit_percent).toBe(81.8);
    expect(res.cache_saved_tokens).toBe(9_200);
  });

  it('computes Anthropic-style cache stats when input_tokens excludes cached_read/write', () => {
    const res = calculateCacheStats({
      input_tokens: 2_050,
      output_tokens: 320,
      cached_read_tokens: 9_200,
      cached_write_tokens: 1_100,
      total_tokens: 12_670,
    });
    expect(res.prompt_total).toBe(12_350);
    expect(res.uncached_input_tokens).toBe(2_050);
    expect(res.cache_hit_percent).toBe(74.5);
    expect(res.cache_saved_tokens).toBe(9_200);
  });

  it('computes exact overall TPS and generation TPS with max(output, thought)', () => {
    const exact = calculateTps(320, 90, 2_450, 2_030);
    expect(exact.tps).toBe(130.61);
    expect(exact.generation_tps).toBe(157.64);

    // When thought_tokens > output_tokens, generated_tokens uses max(output, thought)
    const thoughtHeavy = calculateTps(100, 400, 2_000, 0);
    expect(thoughtHeavy.tps).toBe(200);
    expect(thoughtHeavy.generation_tps).toBe(200);
  });

  it('computes fallback TurnMetrics from usage and accumulates SessionMetrics cleanly', () => {
    const t1 = computeTurnMetricsFromUsage(
      {
        input_tokens: 10_000,
        output_tokens: 250,
        thought_tokens: 50,
        cached_read_tokens: 8_000,
        cached_write_tokens: 0,
        total_tokens: 10_250,
      },
      { duration_ms: 2_500, ttft_ms: 500, generation_ms: 2_000 }
    );
    expect(t1).not.toBeNull();
    expect(t1?.tps).toBe(100);
    expect(t1?.generation_tps).toBe(125);
    expect(t1?.cache_hit_percent).toBe(80);
    expect(t1?.uncached_input_tokens).toBe(2_000);

    const t2 = computeTurnMetricsFromUsage(
      {
        input_tokens: 20_000,
        output_tokens: 550,
        thought_tokens: 100,
        cached_read_tokens: 18_000,
        cached_write_tokens: 0,
        total_tokens: 20_550,
      },
      { duration_ms: 5_500, ttft_ms: 500, generation_ms: 5_000 }
    )!;

    const s1 = accumulateSessionMetrics(null, t1!);
    const s2 = accumulateSessionMetrics(s1, t2);
    expect(s2.turn_count).toBe(2);
    expect(s2.total_input_tokens).toBe(30_000);
    expect(s2.total_cached_read_tokens).toBe(26_000);
    expect(s2.total_uncached_input_tokens).toBe(4_000);
    expect(s2.total_output_tokens).toBe(800);
    expect(s2.avg_tps).toBe(100);
    expect(s2.avg_generation_tps).toBe(114.29);
    expect(s2.cache_hit_percent).toBe(86.7);
    expect(s2.last_ttft_ms).toBe(500);
  });

  it('formats TPS, percentages, durations, and live streaming TPS estimates cleanly', () => {
    expect(formatTps(48.24)).toBe('48.2 tok/s');
    expect(formatPercent1(81.8)).toBe('81.8%');
    expect(formatDurationMs(420)).toBe('420ms');
    expect(formatDurationMs(2_450)).toBe('2.5s');
    expect(formatDurationMs(65_000)).toBe('1m 5s');

    expect(estimateStreamingTps('hi', 1000, 2000)).toBeNull();
    expect(estimateStreamingTps('hello world streaming text', 1000, 1100)).toBeNull();
    const est = estimateStreamingTps('a'.repeat(160), 1_000, 2_000); // 40 tokens in 1s -> 40.0
    expect(est).toBe(40);
  });

  it('round-trips sampled token and duration pairs without counting unavailable usage', () => {
    const output = parseTurnMetrics({
      has_usage: true, output_tokens: 100, duration_ms: 1000, generation_ms: 1000,
    })!;
    const thought = parseTurnMetrics({
      has_usage: true, thought_tokens: 100, duration_ms: 1000,
    })!;
    const unknown = parseTurnMetrics({
      has_usage: false, duration_ms: 9000, generation_ms: 6000,
    })!;
    const first = accumulateSessionMetrics(null, output);
    const second = accumulateSessionMetrics(parseSessionMetrics(first), thought);
    const third = accumulateSessionMetrics(parseSessionMetrics(second), unknown);
    expect(thought.generation_tps).toBe(0);
    expect(third.turn_count).toBe(3);
    expect(third.total_duration_ms).toBe(11_000);
    expect(third.avg_tps).toBe(100);
    expect(third.avg_generation_tps).toBe(100);
    expect(third.last_tps).toBe(100);
    expect(third.samples).toEqual({
      overall_tokens: 200, overall_ms: 2000, generation_tokens: 100, generation_ms: 1000, prompt_tokens: 0,
    });
  });

  it('sums normalized prompt tokens for sessions that change providers', () => {
    const gemini = parseTurnMetrics({
      input_tokens: 1000, output_tokens: 100, cached_read_tokens: 900, cached_write_tokens: 500, total_tokens: 1100,
    })!;
    const anthropic = parseTurnMetrics({
      input_tokens: 100, output_tokens: 100, cached_read_tokens: 100, cached_write_tokens: 100, total_tokens: 400,
    })!;
    const result = accumulateSessionMetrics(accumulateSessionMetrics(null, gemini), anthropic);
    expect(result.cache_hit_percent).toBe(76.9);
    expect(result.samples?.prompt_tokens).toBe(1300);
  });
});
