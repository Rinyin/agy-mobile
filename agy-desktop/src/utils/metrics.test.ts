import { describe, expect, it } from 'vitest';
import {
  accumulateSessionMetrics,
  calculateCacheStats,
  calculateGeneratedTokens,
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

  it('computes exact overall TPS and generation TPS with disjoint vs inclusive generated tokens and >=150ms floor', () => {
    const exact = calculateTps(320, 90, 2_450, 2_030);
    expect(exact.tps).toBe(130.61);
    expect(exact.generation_tps).toBe(157.64);

    // When generationMs < 150ms (including 0), generation_tps does NOT fall back to overall tps
    const thoughtHeavy = calculateTps(100, 400, 2_000, 0);
    expect(thoughtHeavy.tps).toBe(200);
    expect(thoughtHeavy.generation_tps).toBe(0);

    const subThreshold = calculateTps(100, 0, 2_000, 149);
    expect(subThreshold.tps).toBe(50);
    expect(subThreshold.generation_tps).toBe(0);

    const atThreshold = calculateTps(150, 0, 2_000, 150);
    expect(atThreshold.generation_tps).toBe(1000);

    // Gemini inclusive (11250 + 33 = 11283, thought=31) -> max(33, 31) = 33
    expect(calculateGeneratedTokens(33, 31, 11_250, 11_283)).toBe(33);
    // Disjoint output + thought (10000 + 200 + 300 = 10500) -> 500
    expect(calculateGeneratedTokens(200, 300, 10_000, 10_500)).toBe(500);

    // Disjoint Anthropic with cache read/write
    const anthropicDisjoint = computeTurnMetricsFromUsage(
      {
        input_tokens: 2_050,
        output_tokens: 320,
        thought_tokens: 400,
        cached_read_tokens: 9_200,
        cached_write_tokens: 1_100,
        total_tokens: 13_070,
      },
      { duration_ms: 4_000, ttft_ms: 400, generation_ms: 2_000 }
    );
    expect(anthropicDisjoint?.tps).toBe(180); // 720 / 4s
    expect(anthropicDisjoint?.generation_tps).toBe(360); // 720 / 2s

    // Disjoint Gemini with cached_read included in input_tokens
    const geminiDisjoint = computeTurnMetricsFromUsage(
      {
        input_tokens: 10_000,
        output_tokens: 200,
        thought_tokens: 300,
        cached_read_tokens: 8_000,
        cached_write_tokens: 0,
        total_tokens: 10_500,
      },
      { duration_ms: 2_500, ttft_ms: 500, generation_ms: 2_000 }
    );
    expect(geminiDisjoint?.cache_hit_percent).toBe(80);
    expect(geminiDisjoint?.tps).toBe(200); // 500 / 2.5s
    expect(geminiDisjoint?.generation_tps).toBe(250); // 500 / 2s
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
    expect(estimateStreamingTps('hello world streaming text', 1000, 1149)).toBeNull();
    const est = estimateStreamingTps('a'.repeat(160), 1_000, 2_000); // 40 tokens in 1s -> 40.0
    expect(est).toBe(40);

    // Hangul + Kana + CJK Ext-A weighted as 0.65 tok/char; >2s idle gap ignored instead of decaying over wall clock
    const hangulText = '안녕하세요반갑습니다こんにちはカタカナ㐀'; // 20 chars * 0.65 = 13 tokens
    const activeEst = estimateStreamingTps(hangulText, 1_000, 12_000, {
      activeDurationMs: 500,
      lastChunkAtMs: 2_000,
    });
    expect(activeEst).toBe(26); // 13 / 0.5s = 26.0 (10s pause ignored!)

    // Requires >= 150ms active decode
    expect(
      estimateStreamingTps(hangulText, 1_000, 5_000, {
        activeDurationMs: 120,
        lastChunkAtMs: 1_120,
      })
    ).toBeNull();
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
