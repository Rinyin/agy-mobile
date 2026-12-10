/**
 * Zero-dependency 5-band fuzzy matcher with character-index highlighting.
 * Adapted from generalaction/emdash `fuzzy-match.ts` (Apache-2.0).
 */

export type FuzzyBand = 'exact' | 'prefix' | 'boundary' | 'substring' | 'subsequence';

export interface FuzzyMatch {
  band: FuzzyBand;
  score: number;
  matches: number[];
}

export interface RankedFuzzyItem<T> {
  item: T;
  band: FuzzyBand;
  score: number;
  matches: number[];
}

const BAND_BASE: Record<FuzzyBand, number> = {
  exact: 5000,
  prefix: 4000,
  boundary: 3000,
  substring: 2000,
  subsequence: 1000,
};

const SEPARATOR_RE = /[\s/\\_.:-]/;

function isWordBoundary(raw: string, index: number): boolean {
  if (index <= 0) return true;
  const prev = raw[index - 1] ?? '';
  const curr = raw[index] ?? '';
  if (SEPARATOR_RE.test(prev)) return true;
  // camelCase / PascalCase transition: lowercase or digit followed by uppercase
  if (prev >= 'a' && prev <= 'z' && curr >= 'A' && curr <= 'Z') return true;
  if (prev >= '0' && prev <= '9' && curr >= 'A' && curr <= 'Z') return true;
  return false;
}

function getBasenameStart(raw: string): number {
  const slash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
  return slash >= 0 ? slash + 1 : 0;
}

function buildRange(start: number, length: number): number[] {
  const out = new Array<number>(length);
  for (let i = 0; i < length; i += 1) {
    out[i] = start + i;
  }
  return out;
}

function findBestSubsequence(rawTarget: string, tLower: string, qLower: string): number[] | null {
  const qLen = qLower.length;
  const tLen = tLower.length;
  if (qLen === 0 || qLen > tLen) return null;

  // Quick existence check + greedy positions (also used for very long strings)
  const greedy = new Array<number>(qLen);
  let scan = 0;
  for (let qi = 0; qi < qLen; qi += 1) {
    const idx = tLower.indexOf(qLower[qi], scan);
    if (idx === -1) return null;
    greedy[qi] = idx;
    scan = idx + 1;
  }

  // For short-to-medium targets, use deterministic DP to prefer word/path/camelCase
  // boundaries, basename hits, and consecutive runs over earlier noisy matches.
  if (qLen > 48 || tLen > 240) {
    return greedy;
  }

  const basenameStart = getBasenameStart(rawTarget);
  const boundary = new Uint8Array(tLen);
  for (let i = 0; i < tLen; i += 1) {
    boundary[i] = isWordBoundary(rawTarget, i) ? 1 : 0;
  }

  const NEG_INF = -1e9;
  // dp[qi * tLen + ti] = best score matching q[0..qi] ending exactly at t[ti]
  const dp = new Float64Array(qLen * tLen);
  const prevIdx = new Int32Array(qLen * tLen);
  dp.fill(NEG_INF);
  prevIdx.fill(-1);

  const q0 = qLower[0];
  for (let ti = 0; ti < tLen; ti += 1) {
    if (tLower[ti] !== q0) continue;
    let s = 0;
    if (boundary[ti]) s += 16;
    if (ti >= basenameStart) s += 8;
    if (ti === basenameStart) s += 10;
    s -= ti * 0.08;
    dp[ti] = s;
  }

  for (let qi = 1; qi < qLen; qi += 1) {
    const ch = qLower[qi];
    const rowOffset = qi * tLen;
    const prevRowOffset = (qi - 1) * tLen;

    // Best non-adjacent previous match up to ti - 2
    let bestPrevScore = NEG_INF;
    let bestPrevTi = -1;

    for (let ti = qi; ti < tLen; ti += 1) {
      // Incorporate ti - 2 into running best non-adjacent predecessor (penalized by distance)
      if (ti >= 2) {
        const candTi = ti - 2;
        const candVal = dp[prevRowOffset + candTi];
        if (candVal > NEG_INF / 2) {
          const decayed = candVal - (ti - candTi - 1) * 0.6;
          if (bestPrevTi === -1 || decayed > bestPrevScore - (ti - bestPrevTi - 1) * 0.6) {
            bestPrevScore = candVal;
            bestPrevTi = candTi;
          }
        }
      }

      if (tLower[ti] !== ch) continue;

      let chosenPrev = -1;
      let chosenScore = NEG_INF;

      // Option A: consecutive match from ti - 1
      const consecPrev = dp[prevRowOffset + (ti - 1)];
      if (consecPrev > NEG_INF / 2) {
        chosenScore = consecPrev + 14;
        chosenPrev = ti - 1;
      }

      // Option B: non-adjacent best match
      if (bestPrevTi !== -1) {
        const gap = ti - bestPrevTi - 1;
        const nonAdj = bestPrevScore - Math.min(gap * 0.6, 12);
        if (nonAdj > chosenScore) {
          chosenScore = nonAdj;
          chosenPrev = bestPrevTi;
        }
      }

      if (chosenPrev === -1) continue;

      let bonus = 0;
      if (boundary[ti]) bonus += 16;
      if (ti >= basenameStart) bonus += 6;
      if (ti === basenameStart) bonus += 8;
      if (rawTarget[ti] === qLower[qi]) bonus += 0.02;

      dp[rowOffset + ti] = chosenScore + bonus;
      prevIdx[rowOffset + ti] = chosenPrev;
    }
  }

  // Pick best end position on last row
  const lastRow = (qLen - 1) * tLen;
  let bestEnd = -1;
  let bestTotal = NEG_INF;
  for (let ti = qLen - 1; ti < tLen; ti += 1) {
    if (dp[lastRow + ti] > bestTotal) {
      bestTotal = dp[lastRow + ti];
      bestEnd = ti;
    }
  }
  if (bestEnd === -1) return greedy;

  const matches = new Array<number>(qLen);
  let cur = bestEnd;
  for (let qi = qLen - 1; qi >= 0; qi -= 1) {
    matches[qi] = cur;
    cur = prevIdx[qi * tLen + cur];
  }
  return matches;
}

/**
 * Scores `rawQuery` against `rawTarget` across 5 strict precedence bands:
 * 1. `exact`       (5000+) — full case-insensitive equality
 * 2. `prefix`      (4000+) — starts with query
 * 3. `boundary`    (3000+) — contiguous substring starting on a word/camelCase/path boundary
 * 4. `substring`   (2000+) — contiguous substring anywhere in target
 * 5. `subsequence` (1000+) — ordered characters with boundary & consecutive bonuses
 *
 * Returns `null` when no match exists or when query/target is empty.
 */
export function fuzzyMatch(rawQuery: string, rawTarget: string): FuzzyMatch | null {
  const q = rawQuery.trim().toLowerCase();
  if (!q || !rawTarget) return null;

  const tLower = rawTarget.toLowerCase();
  const qLen = q.length;
  const tLen = tLower.length;
  if (qLen > tLen) return null;

  // Band 1: Exact match
  if (tLower === q) {
    return {
      band: 'exact',
      score: BAND_BASE.exact + 500,
      matches: buildRange(0, tLen),
    };
  }

  // Band 2: Prefix match
  if (tLower.startsWith(q)) {
    const ratio = qLen / tLen;
    return {
      band: 'prefix',
      score: BAND_BASE.prefix + Math.round(ratio * 500),
      matches: buildRange(0, qLen),
    };
  }

  // Band 3 & 4: Contiguous substring (check all occurrences to prefer boundary/basename hit)
  const basenameStart = getBasenameStart(rawTarget);
  let firstSubIdx = -1;
  let bestBoundaryIdx = -1;
  let bestBoundaryScore = -1;

  let searchFrom = 0;
  while (searchFrom <= tLen - qLen) {
    const idx = tLower.indexOf(q, searchFrom);
    if (idx === -1) break;
    if (firstSubIdx === -1) firstSubIdx = idx;

    if (isWordBoundary(rawTarget, idx)) {
      let localScore = (qLen / tLen) * 300;
      if (idx === basenameStart) {
        // Exact basename match gets highest priority within boundary band
        localScore += idx + qLen === tLen ? 450 : 320;
      } else if (idx > basenameStart) {
        localScore += 180;
      }
      // Slight preference for earlier boundary matches when outside basename
      localScore -= (idx / tLen) * 40;
      if (localScore > bestBoundaryScore) {
        bestBoundaryScore = localScore;
        bestBoundaryIdx = idx;
      }
    }
    searchFrom = idx + 1;
  }

  if (bestBoundaryIdx !== -1) {
    return {
      band: 'boundary',
      score: BAND_BASE.boundary + Math.max(0, Math.round(bestBoundaryScore)),
      matches: buildRange(bestBoundaryIdx, qLen),
    };
  }

  if (firstSubIdx !== -1) {
    const inBasename = firstSubIdx >= basenameStart ? 120 : 0;
    const ratio = (qLen / tLen) * 300;
    const posPenalty = (firstSubIdx / tLen) * 60;
    return {
      band: 'substring',
      score: BAND_BASE.substring + Math.max(0, Math.round(ratio + inBasename - posPenalty)),
      matches: buildRange(firstSubIdx, qLen),
    };
  }

  // Band 5: Ordered subsequence
  const matches = findBestSubsequence(rawTarget, tLower, q);
  if (!matches) return null;

  let boundaries = 0;
  let consecutive = 0;
  let totalGap = 0;
  let inBasenameCount = 0;

  for (let i = 0; i < matches.length; i += 1) {
    const pos = matches[i];
    if (isWordBoundary(rawTarget, pos)) boundaries += 1;
    if (pos >= basenameStart) inBasenameCount += 1;
    if (i > 0) {
      const gap = pos - matches[i - 1] - 1;
      if (gap === 0) consecutive += 1;
      totalGap += gap;
    }
  }

  const boundaryRatio = boundaries / qLen;
  const consecutiveRatio = qLen === 1 ? 0 : consecutive / (qLen - 1);
  const basenameRatio = inBasenameCount / qLen;
  const gapPenalty = totalGap / tLen;
  const lenPenalty = (tLen - qLen) / tLen;

  const normalized =
    0.3 +
    boundaryRatio * 0.35 +
    consecutiveRatio * 0.25 +
    basenameRatio * 0.15 -
    gapPenalty * 0.12 -
    lenPenalty * 0.08;

  const clamped = Math.max(0, Math.min(1, normalized));
  return {
    band: 'subsequence',
    score: BAND_BASE.subsequence + Math.round(clamped * 800),
    matches,
  };
}

/**
 * Ranks a list of items against `query` using `fuzzyMatch`.
 * When `query` is empty/whitespace, returns items in their original order (respecting `limit`).
 */
export function rankFuzzy<T>(
  items: readonly T[],
  query: string,
  getText: (item: T) => string,
  limit?: number
): RankedFuzzyItem<T>[] {
  const trimmed = query.trim();
  const cap = limit !== undefined && limit >= 0 ? limit : items.length;
  if (!trimmed) {
    return items.slice(0, cap).map((item) => ({
      item,
      band: 'exact',
      score: 0,
      matches: [],
    }));
  }

  const scored: { ranked: RankedFuzzyItem<T>; originalIndex: number }[] = [];
  for (let i = 0; i < items.length; i += 1) {
    const item = items[i];
    const match = fuzzyMatch(trimmed, getText(item));
    if (match) {
      scored.push({
        ranked: {
          item,
          band: match.band,
          score: match.score,
          matches: match.matches,
        },
        originalIndex: i,
      });
    }
  }

  scored.sort((a, b) => {
    if (b.ranked.score !== a.ranked.score) {
      return b.ranked.score - a.ranked.score;
    }
    return a.originalIndex - b.originalIndex;
  });

  return scored.slice(0, cap).map((entry) => entry.ranked);
}
