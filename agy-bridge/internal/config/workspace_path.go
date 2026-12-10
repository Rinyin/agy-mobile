package config

import (
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"
)

const maxWorkspaceLinkHops = 20

// normalizeWindowsNamespace is deliberately independent of the host OS so the
// namespace boundary is also tested by Linux CI. Unknown device paths are denied.
func normalizeWindowsNamespace(raw string) (string, error) {
	p := strings.ReplaceAll(raw, "/", `\`)
	if strings.HasPrefix(p, `\\?\`) || strings.HasPrefix(p, `\\.\`) {
		p = p[4:]
		if strings.HasPrefix(strings.ToUpper(p), `UNC\`) {
			parts := strings.Split(p[4:], `\`)
			if len(parts) < 2 || parts[0] == "" || parts[1] == "" {
				return "", ErrForbiddenPath
			}
			return `\\` + p[4:], nil
		}
		if len(p) < 3 || !isASCIIAlpha(p[0]) || p[1] != ':' || p[2] != '\\' {
			return "", ErrForbiddenPath
		}
	}
	return p, nil
}

// forbiddenWorkspaceLexical never probes a forbidden path. Check both slash
// forms and NTFS aliases before any Lstat/Readlink of a candidate or link target.
func forbiddenWorkspaceLexical(p string) bool {
	if strings.ContainsRune(p, 0) {
		return true
	}
	if _, err := normalizeWindowsNamespace(p); err != nil {
		return true
	}
	for _, part := range strings.Split(strings.ReplaceAll(p, `\`, "/"), "/") {
		if strings.EqualFold(strings.TrimRight(part, ". "), ".gemini") {
			return true
		}
	}
	return false
}

func nativeWorkspacePath(raw string) (string, error) {
	if forbiddenWorkspaceLexical(raw) {
		return "", ErrForbiddenPath
	}
	p := expandPath(raw)
	if runtime.GOOS == "windows" {
		var err error
		p, err = normalizeWindowsNamespace(p)
		if err != nil {
			return "", err
		}
	}
	if forbiddenWorkspaceLexical(p) {
		return "", ErrForbiddenPath
	}
	if !filepath.IsAbs(p) {
		return "", fmt.Errorf("%w: workspace must be absolute", ErrInvalidConfig)
	}
	return filepath.Clean(p), nil
}

func workspaceLink(m os.FileMode) bool {
	return m&os.ModeSymlink != 0 || (runtime.GOOS == "windows" && m&os.ModeIrregular != 0)
}

// ResolveSafeWorkspacePath resolves every existing component, including dangling
// link chains. Missing tails are retained, checked lexically, and may be created
// by EnsureSafeWorkspaceDir. It never calls IsGeminiPath recursively.
func ResolveSafeWorkspacePath(raw string) (string, error) {
	p, err := nativeWorkspacePath(strings.TrimSpace(raw))
	if err != nil {
		return "", err
	}
	hops := 0
	for {
		vol := filepath.VolumeName(p)
		root := vol + string(filepath.Separator)
		parts := strings.Split(strings.TrimPrefix(p[len(vol):], string(filepath.Separator)), string(filepath.Separator))
		cur := root
		restart := false
		for i, part := range parts {
			if part == "" || part == "." {
				continue
			}
			next := filepath.Join(cur, part)
			if forbiddenWorkspaceLexical(next) {
				return "", ErrForbiddenPath
			}
			info, statErr := os.Lstat(next)
			if os.IsNotExist(statErr) {
				out := filepath.Join(append([]string{cur}, parts[i:]...)...)
				if matchesResolvedGeminiRoot(out) {
					return "", ErrForbiddenPath
				}
				return out, nil
			}
			if statErr != nil {
				return "", statErr
			}
			if workspaceLink(info.Mode()) {
				hops++
				if hops > maxWorkspaceLinkHops {
					return "", fmt.Errorf("%w: too many workspace links", ErrForbiddenPath)
				}
				target, linkErr := os.Readlink(next)
				if linkErr != nil {
					return "", fmt.Errorf("%w: read workspace link: %v", ErrForbiddenPath, linkErr)
				}
				if forbiddenWorkspaceLexical(target) {
					return "", ErrForbiddenPath
				}
				if runtime.GOOS == "windows" {
					target, linkErr = normalizeWindowsNamespace(target)
					if linkErr != nil {
						return "", linkErr
					}
				}
				if !filepath.IsAbs(target) {
					target = filepath.Join(cur, target)
				}
				p, err = nativeWorkspacePath(filepath.Join(append([]string{target}, parts[i+1:]...)...))
				if err != nil {
					return "", err
				}
				restart = true
				break
			}
			if !info.IsDir() && i < len(parts)-1 {
				return "", fmt.Errorf("%w: workspace ancestor is not a directory", ErrInvalidConfig)
			}
			cur = next
		}
		if !restart {
			out := filepath.Clean(cur)
			if matchesResolvedGeminiRoot(out) {
				return "", ErrForbiddenPath
			}
			return out, nil
		}
	}
}

// EnsureSafeWorkspaceDir uses Go 1.23 APIs only. Every EEXIST and every existing
// component is rechecked without following a symlink or NTFS junction.
func EnsureSafeWorkspaceDir(raw string) (string, error) {
	return ensureSafeWorkspaceDir(raw, os.Mkdir)
}

func ensureSafeWorkspaceDir(raw string, mkdir func(string, os.FileMode) error) (string, error) {
	p, err := ResolveSafeWorkspacePath(raw)
	if err != nil {
		return "", err
	}
	vol := filepath.VolumeName(p)
	cur := vol + string(filepath.Separator)
	for _, part := range strings.Split(strings.TrimPrefix(p[len(vol):], string(filepath.Separator)), string(filepath.Separator)) {
		if part == "" {
			continue
		}
		cur = filepath.Join(cur, part)
		if forbiddenWorkspaceLexical(cur) {
			return "", ErrForbiddenPath
		}
		info, err := os.Lstat(cur)
		if os.IsNotExist(err) {
			if mkErr := mkdir(cur, 0755); mkErr != nil && !os.IsExist(mkErr) {
				return "", mkErr
			}
			info, err = os.Lstat(cur)
		}
		if err != nil {
			return "", err
		}
		if workspaceLink(info.Mode()) || !info.IsDir() {
			return "", fmt.Errorf("%w: workspace changed during creation", ErrForbiddenPath)
		}
	}
	checked, err := ResolveSafeWorkspacePath(p)
	if err != nil {
		return "", err
	}
	if !PathsEqual(checked, p) {
		return "", fmt.Errorf("%w: workspace changed during creation", ErrForbiddenPath)
	}
	return checked, nil
}
