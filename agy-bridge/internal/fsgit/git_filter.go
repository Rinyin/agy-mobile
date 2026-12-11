package fsgit

import (
	"strconv"
	"strings"
)

func decodeGitPath(path string) (string, bool) {
	if strings.HasPrefix(path, `"`) {
		decoded, err := strconv.Unquote(path)
		return decoded, err == nil
	}
	return path, path != ""
}

func quotedGitPathEnd(text string) int {
	escaped := false
	for i := 1; i < len(text); i++ {
		if escaped {
			escaped = false
		} else if text[i] == '\\' {
			escaped = true
		} else if text[i] == '"' {
			return i + 1
		}
	}
	return -1
}

func safeGitDiffHeader(header string) bool {
	text := strings.TrimPrefix(header, "diff --git ")
	var oldPath, newPath string
	if strings.HasPrefix(text, `"`) {
		end := quotedGitPathEnd(text)
		if end < 0 || end >= len(text) || text[end] != ' ' {
			return false
		}
		oldPath, newPath = text[:end], text[end+1:]
	} else {
		// Git leaves spaces unquoted. Refuse ambiguous separators rather than
		// risk interpreting a forbidden source or destination as hunk text.
		separator := -1
		for i := 0; i < len(text); i++ {
			if strings.HasPrefix(text[i:], " b/") || strings.HasPrefix(text[i:], ` "b/`) {
				if separator >= 0 {
					return false
				}
				separator = i
			}
		}
		if separator < 0 {
			return false
		}
		oldPath, newPath = text[:separator], text[separator+1:]
	}
	oldPath, oldOK := decodeGitPath(oldPath)
	newPath, newOK := decodeGitPath(newPath)
	return oldOK && newOK && strings.HasPrefix(oldPath, "a/") && strings.HasPrefix(newPath, "b/") &&
		!HasGeminiSegment(oldPath) && !HasGeminiSegment(newPath)
}

func safeGitDiffSection(section string) bool {
	first, _, _ := strings.Cut(section, "\n")
	if !strings.HasPrefix(first, "diff --git ") || !safeGitDiffHeader(first) {
		return false
	}
	for _, line := range strings.Split(section, "\n") {
		if strings.HasPrefix(line, "@@") || line == "GIT binary patch" {
			break
		}
		for _, prefix := range []string{"rename from ", "rename to ", "copy from ", "copy to ", "--- ", "+++ "} {
			if strings.HasPrefix(line, prefix) {
				path, ok := decodeGitPath(strings.TrimPrefix(line, prefix))
				if !ok || HasGeminiSegment(path) {
					return false
				}
			}
		}
		if strings.HasPrefix(line, "Binary files ") {
			paths := strings.Split(strings.TrimSuffix(strings.TrimPrefix(line, "Binary files "), " differ"), " and ")
			if len(paths) != 2 {
				return false
			}
			for _, raw := range paths {
				path, ok := decodeGitPath(raw)
				if !ok || HasGeminiSegment(path) {
					return false
				}
			}
		}
	}
	return true
}

// Defense in depth: drop an entire patch (including rename and binary payload)
// if either path is forbidden or its headers cannot be parsed safely.
func filterSafeGitDiff(diff string) string {
	var result strings.Builder
	start := -1
	for offset := 0; offset < len(diff); {
		line, rest, found := strings.Cut(diff[offset:], "\n")
		if strings.HasPrefix(line, "diff --") {
			if start >= 0 && safeGitDiffSection(diff[start:offset]) {
				result.WriteString(diff[start:offset])
			}
			start = offset
		}
		if !found {
			break
		}
		offset = len(diff) - len(rest)
	}
	if start >= 0 && safeGitDiffSection(diff[start:]) {
		result.WriteString(diff[start:])
	}
	return result.String()
}

func filterSafeGitStat(stat string) string {
	var result strings.Builder
	for _, line := range strings.Split(stat, "\n") {
		path, _, _ := strings.Cut(line, "|")
		path = strings.TrimSpace(path)
		if strings.HasPrefix(path, `"`) {
			decoded, ok := decodeGitPath(path)
			if !ok {
				continue
			}
			path = decoded
		}
		// --stat may condense renames as sub/{.gemini => safe}/file or
		// abbreviate long paths, so segment matching alone is insufficient.
		if HasGeminiSegment(path) || strings.Contains(strings.ToLower(path), ".gemini") {
			continue
		}
		if result.Len() > 0 {
			result.WriteByte('\n')
		}
		result.WriteString(line)
	}
	return result.String()
}
