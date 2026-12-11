import type { ContextUsage, SessionMetrics, SessionMetricSamples, TurnMetrics } from '../types/models';

export const MIN_GENERATION_DURATION_MS = 150;
export const MAX_STREAM_CHUNK_GAP_MS = 2000;

export interface CacheStatsInput {
  input_tokens: number;
  output_tokens?: number;
  thought_tokens?: number;
  cached_read_tokens: number;
  cached_write_tokens?: number;
  total_tokens?: number;
}

export interface CacheStatsResult {
  prompt_total: number;
  uncached_input_tokens: number;
  cache_hit_percent: number;
  cache_saved_tokens: number;
}

function round1(v: number): number {
  if (!Number.isFinite(v)) return 0;
  return Math.round(v * 10) / 10;
}

function round2(v: number): number {
  if (!Number.isFinite(v)) return 0;
  return Math.round(v * 100) / 100;
}

function clamp(v: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, v));
}

function safeNonNegInt(v: unknown): number {
  if (typeof v !== 'number' || !Number.isFinite(v) || v <= 0) return 0;
  return Math.floor(v);
}

function safeNonNegNum(v: unknown): number {
  if (typeof v !== 'number' || !Number.isFinite(v) || v <= 0) return 0;
  return v;
}

/**
 * Exact shared Cache Calculation Rule (#61):
 * Handles BOTH Gemini-style (where `input_tokens` includes `cached_read_tokens`)
 * AND Anthropic-style (where `input_tokens` excludes `cached_read_tokens` & `cached_write_tokens`).
 */
export function calculateCacheStats(input: CacheStatsInput): CacheStatsResult {
  const inputTokens = safeNonNegInt(input.input_tokens);
  const outputTokens = safeNonNegInt(input.output_tokens ?? 0);
  const thoughtTokens = safeNonNegInt(input.thought_tokens ?? 0);
  const cachedRead = safeNonNegInt(input.cached_read_tokens);
  const cachedWrite = safeNonNegInt(input.cached_write_tokens ?? 0);
  const totalTokens = safeNonNegInt(input.total_tokens ?? 0);

  let promptTotal: number;
  let uncachedInputTokens: number;

  const isGeminiInclusive = totalTokens > 0 && inputTokens + outputTokens >= totalTokens - 4;
  const isGeminiDisjoint =
    totalTokens > 0 &&
    thoughtTokens > 0 &&
    inputTokens + outputTokens + thoughtTokens >= totalTokens - 4 &&
    inputTokens + cachedRead + cachedWrite + Math.max(outputTokens, thoughtTokens) > totalTokens + 4;

  if (
    cachedRead <= inputTokens &&
    (totalTokens > 0 ? isGeminiInclusive || isGeminiDisjoint : cachedRead > 0)
  ) {
    // Gemini-style: input_tokens already includes cached_read_tokens
    promptTotal = inputTokens;
    uncachedInputTokens = inputTokens - cachedRead;
  } else {
    // Anthropic-style (or zero cached_read): input_tokens excludes cached_read & cached_write
    promptTotal = inputTokens + cachedRead + cachedWrite;
    uncachedInputTokens = inputTokens;
  }

  const cacheHitPercent =
    promptTotal > 0 ? round1(clamp((cachedRead / promptTotal) * 100, 0, 100)) : 0;

  return {
    prompt_total: promptTotal,
    uncached_input_tokens: uncachedInputTokens,
    cache_hit_percent: cacheHitPercent,
    cache_saved_tokens: cachedRead,
  };
}

/**
 * Matches bridge's generated-token accounting:
 * - Disjoint output + thought when `total >= promptTotal + output + thought - 4`
 * - Otherwise inclusive `max(output, thought)`
 */
export function calculateGeneratedTokens(
  outputTokens: number,
  thoughtTokens: number,
  promptTotal = 0,
  totalTokens = 0
): number {
  const output = safeNonNegInt(outputTokens);
  const thought = safeNonNegInt(thoughtTokens);
  const prompt = safeNonNegInt(promptTotal);
  const total = safeNonNegInt(totalTokens);
  if (total > 0 && output > 0 && thought > 0 && total >= prompt + output + thought - 4) {
    return output + thought;
  }
  return Math.max(output, thought);
}

/**
 * Exact shared TPS Calculation Rule:
 * - `generated_tokens = calculateGeneratedTokens(output, thought, promptTotal, total)`
 * - `tps = round2(generated_tokens / (duration_ms / 1000))` when `duration_ms > 0`
 * - `generation_tps = round2(generated_tokens / (generation_ms / 1000))` when `generation_ms >= 150` else `0`
 */
export function calculateTps(
  outputTokens: number,
  thoughtTokens: number,
  durationMs: number,
  generationMs = 0,
  promptTotal = 0,
  totalTokens = 0
): { tps: number; generation_tps: number } {
  const generated = calculateGeneratedTokens(outputTokens, thoughtTokens, promptTotal, totalTokens);
  const dur = safeNonNegInt(durationMs);
  const gen = safeNonNegInt(generationMs);
  const tps = dur > 0 ? round2(generated / (dur / 1000)) : 0;
  const generation_tps =
    gen >= MIN_GENERATION_DURATION_MS ? round2(generated / (gen / 1000)) : 0;
  return { tps, generation_tps };
}

/**
 * Fallback helper when an older bridge emits `usage` on `turn.completed` without `turn_metrics`.
 */
export function computeTurnMetricsFromUsage(
  usage: Pick<
    ContextUsage,
    | 'input_tokens'
    | 'output_tokens'
    | 'thought_tokens'
    | 'cached_read_tokens'
    | 'cached_write_tokens'
    | 'total_tokens'
  >,
  timing?: { duration_ms?: number; ttft_ms?: number; generation_ms?: number }
): TurnMetrics | null {
  const inputTokens = safeNonNegInt(usage.input_tokens);
  const outputTokens = safeNonNegInt(usage.output_tokens);
  const thoughtTokens = safeNonNegInt(usage.thought_tokens);
  const cachedRead = safeNonNegInt(usage.cached_read_tokens);
  const cachedWrite = safeNonNegInt(usage.cached_write_tokens);
  const totalTokens = safeNonNegInt(usage.total_tokens);
  const durationMs = safeNonNegInt(timing?.duration_ms ?? 0);
  const ttftMs = safeNonNegInt(timing?.ttft_ms ?? 0);
  const rawGenerationMs = safeNonNegInt(timing?.generation_ms ?? 0);
  const generationMs = rawGenerationMs >= MIN_GENERATION_DURATION_MS ? rawGenerationMs : 0;

  if (
    inputTokens === 0 &&
    outputTokens === 0 &&
    thoughtTokens === 0 &&
    cachedRead === 0 &&
    cachedWrite === 0 &&
    totalTokens === 0 &&
    durationMs === 0
  ) {
    return null;
  }

  const cache = calculateCacheStats({
    input_tokens: inputTokens,
    output_tokens: outputTokens,
    thought_tokens: thoughtTokens,
    cached_read_tokens: cachedRead,
    cached_write_tokens: cachedWrite,
    total_tokens: totalTokens,
  });
  const { tps, generation_tps } = calculateTps(
    outputTokens,
    thoughtTokens,
    durationMs,
    generationMs,
    cache.prompt_total,
    totalTokens
  );

  return {
    has_usage: true,
    duration_ms: durationMs,
    ttft_ms: ttftMs,
    generation_ms: generationMs,
    input_tokens: inputTokens,
    output_tokens: outputTokens,
    thought_tokens: thoughtTokens,
    cached_read_tokens: cachedRead,
    cached_write_tokens: cachedWrite,
    uncached_input_tokens: cache.uncached_input_tokens,
    total_tokens: totalTokens || inputTokens + outputTokens,
    tps,
    generation_tps,
    cache_hit_percent: cache.cache_hit_percent,
    cache_saved_tokens: cache.cache_saved_tokens,
  };
}

function readNum(obj: Record<string, unknown>, ...keys: string[]): number | undefined {
  for (const k of keys) {
    const v = obj[k];
    if (typeof v === 'number' && Number.isFinite(v)) return v;
  }
  return undefined;
}

export function parseTurnMetrics(raw: unknown): TurnMetrics | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const o = raw as Record<string, unknown>;

  const rawHasUsage = o.has_usage ?? o.hasUsage;
  const has_usage = typeof rawHasUsage === 'boolean' ? rawHasUsage : undefined;
  const duration_ms = safeNonNegInt(readNum(o, 'duration_ms', 'durationMs'));
  const ttft_ms = safeNonNegInt(readNum(o, 'ttft_ms', 'ttftMs'));
  const generation_ms = safeNonNegInt(readNum(o, 'generation_ms', 'generationMs'));
  const input_tokens = safeNonNegInt(readNum(o, 'input_tokens', 'inputTokens'));
  const output_tokens = safeNonNegInt(readNum(o, 'output_tokens', 'outputTokens'));
  const thought_tokens = safeNonNegInt(readNum(o, 'thought_tokens', 'thoughtTokens'));
  const cached_read_tokens = safeNonNegInt(readNum(o, 'cached_read_tokens', 'cachedReadTokens'));
  const cached_write_tokens = safeNonNegInt(readNum(o, 'cached_write_tokens', 'cachedWriteTokens'));
  const total_tokens = safeNonNegInt(readNum(o, 'total_tokens', 'totalTokens'));

  const computedCache = calculateCacheStats({
    input_tokens,
    output_tokens,
    thought_tokens,
    cached_read_tokens,
    cached_write_tokens,
    total_tokens,
  });
  const computedTps = calculateTps(
    output_tokens,
    thought_tokens,
    duration_ms,
    generation_ms,
    computedCache.prompt_total,
    total_tokens
  );

  const rawUncached = readNum(o, 'uncached_input_tokens', 'uncachedInputTokens');
  const rawTps = readNum(o, 'tps');
  const rawGenTps = readNum(o, 'generation_tps', 'generationTps');
  const rawCacheHit = readNum(o, 'cache_hit_percent', 'cacheHitPercent');
  const rawSaved = readNum(o, 'cache_saved_tokens', 'cacheSavedTokens');

  const uncached_input_tokens =
    rawUncached !== undefined ? safeNonNegInt(rawUncached) : computedCache.uncached_input_tokens;
  const tps = rawTps !== undefined ? round2(safeNonNegNum(rawTps)) : computedTps.tps;
  const generation_tps =
    rawGenTps !== undefined
      ? generation_ms >= MIN_GENERATION_DURATION_MS
        ? round2(safeNonNegNum(rawGenTps))
        : 0
      : computedTps.generation_tps;
  const cache_hit_percent =
    rawCacheHit !== undefined
      ? round1(clamp(rawCacheHit, 0, 100))
      : computedCache.cache_hit_percent;
  const cache_saved_tokens =
    rawSaved !== undefined ? safeNonNegInt(rawSaved) : computedCache.cache_saved_tokens;

  const hasAny =
    duration_ms > 0 ||
    ttft_ms > 0 ||
    input_tokens > 0 ||
    output_tokens > 0 ||
    thought_tokens > 0 ||
    cached_read_tokens > 0 ||
    total_tokens > 0 ||
    tps > 0 ||
    generation_tps > 0;

  if (!hasAny && has_usage === undefined) return null;

  return {
    has_usage,
    duration_ms,
    ttft_ms,
    generation_ms,
    input_tokens,
    output_tokens,
    thought_tokens,
    cached_read_tokens,
    cached_write_tokens,
    uncached_input_tokens,
    total_tokens,
    tps,
    generation_tps,
    cache_hit_percent,
    cache_saved_tokens,
  };
}

export function parseSessionMetrics(raw: unknown): SessionMetrics | null {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return null;
  const o = raw as Record<string, unknown>;

  const turn_count = safeNonNegInt(readNum(o, 'turn_count', 'turnCount'));
  const total_input_tokens = safeNonNegInt(readNum(o, 'total_input_tokens', 'totalInputTokens'));
  const total_output_tokens = safeNonNegInt(readNum(o, 'total_output_tokens', 'totalOutputTokens'));
  const total_thought_tokens = safeNonNegInt(readNum(o, 'total_thought_tokens', 'totalThoughtTokens'));
  const total_cached_read_tokens = safeNonNegInt(
    readNum(o, 'total_cached_read_tokens', 'totalCachedReadTokens')
  );
  const total_cached_write_tokens = safeNonNegInt(
    readNum(o, 'total_cached_write_tokens', 'totalCachedWriteTokens')
  );
  const total_uncached_input_tokens = safeNonNegInt(
    readNum(o, 'total_uncached_input_tokens', 'totalUncachedInputTokens')
  );
  const total_tokens = safeNonNegInt(readNum(o, 'total_tokens', 'totalTokens'));
  const total_duration_ms = safeNonNegInt(readNum(o, 'total_duration_ms', 'totalDurationMs'));
  const total_generation_ms = safeNonNegInt(readNum(o, 'total_generation_ms', 'totalGenerationMs'));
  const last_tps = round2(safeNonNegNum(readNum(o, 'last_tps', 'lastTps')));
  const last_generation_tps = round2(
    safeNonNegNum(readNum(o, 'last_generation_tps', 'lastGenerationTps'))
  );
  const avg_tps = round2(safeNonNegNum(readNum(o, 'avg_tps', 'avgTps')));
  const avg_generation_tps = round2(
    safeNonNegNum(readNum(o, 'avg_generation_tps', 'avgGenerationTps'))
  );
  const last_ttft_ms = safeNonNegInt(readNum(o, 'last_ttft_ms', 'lastTtftMs'));
  const last_cache_hit_percent = round1(
    clamp(safeNonNegNum(readNum(o, 'last_cache_hit_percent', 'lastCacheHitPercent')), 0, 100)
  );
  const rawCacheHit = readNum(o, 'cache_hit_percent', 'cacheHitPercent');
  const computedCache = calculateCacheStats({
    input_tokens: total_input_tokens,
    output_tokens: total_output_tokens,
    thought_tokens: total_thought_tokens,
    cached_read_tokens: total_cached_read_tokens,
    cached_write_tokens: total_cached_write_tokens,
    total_tokens,
  });
  const cache_hit_percent =
    rawCacheHit !== undefined ? round1(clamp(rawCacheHit, 0, 100)) : computedCache.cache_hit_percent;
  const rawSamples = o.samples;
  let samples: SessionMetricSamples | undefined;
  if (rawSamples && typeof rawSamples === 'object' && !Array.isArray(rawSamples)) {
    const fields = rawSamples as Record<string, unknown>;
    samples = {
      overall_tokens: safeNonNegInt(readNum(fields, 'overall_tokens')),
      overall_ms: safeNonNegInt(readNum(fields, 'overall_ms')),
      generation_tokens: safeNonNegInt(readNum(fields, 'generation_tokens')),
      generation_ms: safeNonNegInt(readNum(fields, 'generation_ms')),
      prompt_tokens: safeNonNegInt(readNum(fields, 'prompt_tokens')),
    };
  }

  const hasAny =
    turn_count > 0 ||
    total_tokens > 0 ||
    total_input_tokens > 0 ||
    total_output_tokens > 0 ||
    last_tps > 0 ||
    avg_tps > 0;
  if (!hasAny) return null;

  return {
    turn_count,
    total_input_tokens,
    total_output_tokens,
    total_thought_tokens,
    total_cached_read_tokens,
    total_cached_write_tokens,
    total_uncached_input_tokens,
    total_tokens,
    total_duration_ms,
    total_generation_ms,
    last_tps,
    last_generation_tps,
    avg_tps,
    avg_generation_tps,
    last_ttft_ms,
    last_cache_hit_percent,
    cache_hit_percent,
    samples,
  };
}

/**
 * Fallback cumulative session metrics aggregator when older bridges omit `session_metrics`.
 */
export function accumulateSessionMetrics(
  prev: SessionMetrics | null,
  turn: TurnMetrics
): SessionMetrics {
  const turn_count = (prev?.turn_count ?? 0) + 1;
  const total_input_tokens = (prev?.total_input_tokens ?? 0) + turn.input_tokens;
  const total_output_tokens = (prev?.total_output_tokens ?? 0) + turn.output_tokens;
  const total_thought_tokens = (prev?.total_thought_tokens ?? 0) + turn.thought_tokens;
  const total_cached_read_tokens = (prev?.total_cached_read_tokens ?? 0) + turn.cached_read_tokens;
  const total_cached_write_tokens = (prev?.total_cached_write_tokens ?? 0) + turn.cached_write_tokens;
  const total_uncached_input_tokens =
    (prev?.total_uncached_input_tokens ?? 0) + turn.uncached_input_tokens;
  const total_tokens = (prev?.total_tokens ?? 0) + turn.total_tokens;
  const total_duration_ms = (prev?.total_duration_ms ?? 0) + turn.duration_ms;
  const total_generation_ms = (prev?.total_generation_ms ?? 0) + turn.generation_ms;

  const previousPrompt = prev && !prev.samples ? calculateCacheStats({
    input_tokens: prev.total_input_tokens,
    output_tokens: prev.total_output_tokens,
    thought_tokens: prev.total_thought_tokens,
    cached_read_tokens: prev.total_cached_read_tokens,
    cached_write_tokens: prev.total_cached_write_tokens,
    total_tokens: prev.total_tokens,
  }).prompt_total : 0;
  const previousGenerated = prev
    ? calculateGeneratedTokens(
        prev.total_output_tokens,
        prev.total_thought_tokens,
        previousPrompt,
        prev.total_tokens
      )
    : 0;
  const samples: SessionMetricSamples = prev?.samples ? { ...prev.samples } : {
    overall_tokens: previousGenerated,
    overall_ms: prev?.total_duration_ms ?? 0,
    generation_tokens: previousGenerated,
    generation_ms:
      (prev?.total_generation_ms ?? 0) >= MIN_GENERATION_DURATION_MS
        ? prev?.total_generation_ms ?? 0
        : (prev?.avg_generation_tps ?? 0) > 0
          ? prev?.total_duration_ms ?? 0
          : 0,
    prompt_tokens: previousPrompt,
  };
  const hasUsage = turn.has_usage ?? (
    turn.input_tokens > 0 || turn.output_tokens > 0 || turn.thought_tokens > 0 ||
    turn.cached_read_tokens > 0 || turn.cached_write_tokens > 0 || turn.total_tokens > 0
  );
  const hasOverallSample = hasUsage && turn.duration_ms > 0;
  const hasActiveGenSample =
    hasUsage && turn.generation_ms >= MIN_GENERATION_DURATION_MS && turn.generation_tps > 0;
  if (hasUsage) {
    const turnPrompt = calculateCacheStats(turn).prompt_total;
    const generated = calculateGeneratedTokens(
      turn.output_tokens,
      turn.thought_tokens,
      turnPrompt,
      turn.total_tokens
    );
    if (hasOverallSample) {
      samples.overall_tokens += generated;
      samples.overall_ms += turn.duration_ms;
    }
    const generationMs =
      turn.generation_ms >= MIN_GENERATION_DURATION_MS
        ? turn.generation_ms
        : turn.has_usage === undefined && turn.generation_ms === 0 && turn.generation_tps > 0
          ? turn.duration_ms
          : 0;
    if (generationMs >= MIN_GENERATION_DURATION_MS) {
      samples.generation_tokens += generated;
      samples.generation_ms += generationMs;
    }
    samples.prompt_tokens += turnPrompt;
  }

  return {
    turn_count,
    total_input_tokens,
    total_output_tokens,
    total_thought_tokens,
    total_cached_read_tokens,
    total_cached_write_tokens,
    total_uncached_input_tokens,
    total_tokens,
    total_duration_ms,
    total_generation_ms,
    last_tps: hasOverallSample ? turn.tps : prev?.last_tps ?? 0,
    last_generation_tps: hasActiveGenSample
      ? turn.generation_tps
      : hasOverallSample
        ? 0
        : prev?.last_generation_tps ?? 0,
    avg_tps: calculateTps(samples.overall_tokens, 0, samples.overall_ms).tps,
    avg_generation_tps: calculateTps(
      samples.generation_tokens,
      0,
      samples.generation_ms,
      samples.generation_ms
    ).generation_tps,
    last_ttft_ms: hasOverallSample ? turn.ttft_ms : prev?.last_ttft_ms ?? 0,
    last_cache_hit_percent: hasUsage ? turn.cache_hit_percent : prev?.last_cache_hit_percent ?? 0,
    cache_hit_percent: samples.prompt_tokens > 0
      ? round1(clamp(total_cached_read_tokens * 100 / samples.prompt_tokens, 0, 100))
      : 0,
    samples,
  };
}

/**
 * Formats tokens-per-second cleanly, e.g. `48.2 tok/s`.
 */
export function formatTps(tps: number): string {
  if (!Number.isFinite(tps) || tps <= 0) return '0.0 tok/s';
  return `${tps.toFixed(1)} tok/s`;
}

/**
 * Formats cache hit percentage cleanly, e.g. `81.8%`.
 */
export function formatPercent1(pct: number): string {
  if (!Number.isFinite(pct) || pct <= 0) return '0.0%';
  return `${clamp(pct, 0, 100).toFixed(1)}%`;
}

/**
 * Formats latency/duration cleanly, e.g. `420ms`, `2.4s`, `1m 12s`.
 */
export function formatDurationMs(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return '0ms';
  if (ms < 1000) return `${Math.round(ms)}ms`;
  const sec = ms / 1000;
  if (sec < 60) return `${sec.toFixed(1)}s`;
  const mins = Math.floor(sec / 60);
  const remSec = Math.round(sec % 60);
  return remSec > 0 ? `${mins}m ${remSec}s` : `${mins}m`;
}

function isCjkOrKanaOrHangul(code: number): boolean {
  return (
    (code >= 0x3040 && code <= 0x30ff) ||
    (code >= 0x3400 && code <= 0x4dbf) ||
    (code >= 0x4e00 && code <= 0x9fff) ||
    (code >= 0xac00 && code <= 0xd7af) ||
    (code >= 0xf900 && code <= 0xfaff)
  );
}

export interface StreamingTpsTiming {
  activeDurationMs?: number;
  lastChunkAtMs?: number;
}

/**
 * Estimates live streaming tokens/sec while an Agent message is generating.
 * Uses CJK/Kana/Hangul-aware rough token estimation (~1.5 chars/token vs ~4 chars/token)
 * over active chunk intervals (ignoring >2000ms pause gaps) and requires >=150ms active decode.
 */
export function estimateStreamingTps(
  text: string,
  startedAtMs: number | undefined,
  nowMs: number = Date.now(),
  timing?: StreamingTpsTiming
): number | null {
  if (!text || text.length < 4) return null;

  let elapsedMs = 0;
  if (timing && (timing.activeDurationMs !== undefined || timing.lastChunkAtMs !== undefined)) {
    const active = safeNonNegInt(timing.activeDurationMs ?? 0);
    const lastTs = timing.lastChunkAtMs ?? startedAtMs;
    const tailGap = lastTs !== undefined ? nowMs - lastTs : 0;
    const boundedTail = tailGap > 0 && tailGap <= MAX_STREAM_CHUNK_GAP_MS ? tailGap : 0;
    elapsedMs = active + boundedTail;
  } else {
    if (!startedAtMs) return null;
    const wall = nowMs - startedAtMs;
    elapsedMs = wall > 0 && wall <= MAX_STREAM_CHUNK_GAP_MS ? wall : 0;
  }
  if (elapsedMs < MIN_GENERATION_DURATION_MS) return null;

  let estimatedTokens = 0;
  for (let i = 0; i < text.length; i++) {
    estimatedTokens += isCjkOrKanaOrHangul(text.charCodeAt(i)) ? 0.65 : 0.25;
  }
  const tokens = Math.max(1, estimatedTokens);
  const tps = tokens / (elapsedMs / 1000);
  if (!Number.isFinite(tps) || tps <= 0) return null;
  return round1(tps);
}
