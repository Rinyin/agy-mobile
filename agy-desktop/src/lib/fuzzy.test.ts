import { describe, expect, it } from 'vitest';
import { fuzzyMatch, rankFuzzy } from './fuzzy';

describe('fuzzyMatch & rankFuzzy', () => {
  it('enforces strict 5-band precedence: exact > prefix > boundary > substring > subsequence', () => {
    const exact = fuzzyMatch('palette', 'palette');
    const prefix = fuzzyMatch('palette', 'paletteMode');
    const boundary = fuzzyMatch('palette', 'src/components/CommandPalette.tsx');
    const substring = fuzzyMatch('palette', 'superpalettes');
    const subsequence = fuzzyMatch('palette', 'p_a_l_e_t_t_e');

    expect(exact?.band).toBe('exact');
    expect(prefix?.band).toBe('prefix');
    expect(boundary?.band).toBe('boundary');
    expect(substring?.band).toBe('substring');
    expect(subsequence?.band).toBe('subsequence');

    expect(exact!.score).toBeGreaterThan(prefix!.score);
    expect(prefix!.score).toBeGreaterThan(boundary!.score);
    expect(boundary!.score).toBeGreaterThan(substring!.score);
    expect(substring!.score).toBeGreaterThan(subsequence!.score);
  });

  it('detects camelCase and path-segment boundaries with exact highlight indices', () => {
    const camel = fuzzyMatch('palette', 'CommandPalette');
    expect(camel).not.toBeNull();
    expect(camel!.band).toBe('boundary');
    expect(camel!.matches).toEqual([7, 8, 9, 10, 11, 12, 13]);
    expect(camel!.matches.map((i) => 'CommandPalette'[i]).join('')).toBe('Palette');

    const pathSeg = fuzzyMatch('fuzzy', 'agy-desktop/src/lib/fuzzy.ts');
    expect(pathSeg).not.toBeNull();
    expect(pathSeg!.band).toBe('boundary');
    expect(pathSeg!.matches.map((i) => 'agy-desktop/src/lib/fuzzy.ts'[i]).join('')).toBe('fuzzy');
  });

  it('prefers basename and camelCase initials for subsequence queries on file paths', () => {
    const candidates = [
      'src/context/provider/config.ts',
      'src/components/modals/CommandPalette.tsx',
      'src/scripts/check_paths.sh',
    ];
    const ranked = rankFuzzy(candidates, 'cp', (s) => s);
    expect(ranked.length).toBe(3);
    // `CommandPalette.tsx` hits basename + camelCase boundaries (C, P)
    expect(ranked[0].item).toBe('src/components/modals/CommandPalette.tsx');
    const matchedChars = ranked[0].matches.map((i) => ranked[0].item[i]).join('');
    expect(matchedChars).toBe('CP');
  });

  it('prioritizes exact basename boundary match over longer basename prefix', () => {
    const ranked = rankFuzzy(
      ['src/AppProvider.tsx', 'src/App.tsx', 'src/nested/myApp.tsx'],
      'App.tsx',
      (s) => s
    );
    expect(ranked[0].item).toBe('src/App.tsx');
    expect(ranked[0].band).toBe('boundary');
  });

  it('handles empty, whitespace, non-matching, and Unicode/CJK queries cleanly', () => {
    expect(fuzzyMatch('', 'anything')).toBeNull();
    expect(fuzzyMatch('   ', 'anything')).toBeNull();
    expect(fuzzyMatch('xyz', '')).toBeNull();
    expect(fuzzyMatch('longerquery', 'short')).toBeNull();
    expect(fuzzyMatch('zzz', 'CommandPalette')).toBeNull();

    const cjk = fuzzyMatch('快捷键', '打开快捷键速查表');
    expect(cjk).not.toBeNull();
    expect(cjk!.band).toBe('substring');
    expect(cjk!.matches).toEqual([2, 3, 4]);
    expect(cjk!.matches.map((i) => '打开快捷键速查表'[i]).join('')).toBe('快捷键');
  });

  it('rankFuzzy returns original order on empty query and respects limit', () => {
    const items = ['alpha', 'beta', 'gamma', 'delta'];
    const empty = rankFuzzy(items, '  ', (s) => s, 2);
    expect(empty.map((r) => r.item)).toEqual(['alpha', 'beta']);
    expect(empty.every((r) => r.matches.length === 0)).toBe(true);

    const limited = rankFuzzy(['a_file', 'b_file', 'c_file', 'file'], 'file', (s) => s, 2);
    expect(limited).toHaveLength(2);
    expect(limited[0].item).toBe('file');
    expect(limited[0].band).toBe('exact');
  });
});
