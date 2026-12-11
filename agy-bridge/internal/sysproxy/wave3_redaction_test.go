package sysproxy

import (
	"strings"
	"testing"
)

func TestWave3RedactTextSecretsWithoutURLs(t *testing.T) {
	for _, input := range []string{
		"Authorization: Bearer secret_tok", "aUtHoRiZaTiOn: bEaReR secret_tok", "standalone Bearer secret_tok",
		`~/.gemini/secret_tok`, `%USERPROFILE%\.gemini\secret_tok`, `/home/fixture/.GEMINI/secret_tok`,
		`C:\Users\fixture\.gemini.\secret_tok`, `sub/.gemini/secret_tok`, `sub\.gemini \secret_tok`,
		`"C:\Users\Fixture User\.gemini.\secret_tok with spaces.txt"`,
	} {
		got := RedactText(input)
		if strings.Contains(got, "secret_tok") || strings.Contains(strings.ToLower(got), ".gemini") {
			t.Fatalf("secret leaked from %q: %q", input, got)
		}
	}
	if got := RedactText("Authorization: Bearer secret_tok"); got != "Authorization: Bearer [REDACTED]" {
		t.Fatalf("bearer prefix changed: %q", got)
	}
	if got := RedactText("normal .gemini-backup/file and ordinary text"); got != "normal .gemini-backup/file and ordinary text" {
		t.Fatalf("ordinary text changed: %q", got)
	}
	if got := RedactText("http://user:password@proxy:8080"); strings.Contains(got, "password") {
		t.Fatalf("proxy credentials leaked: %q", got)
	}
	if got := RedactText("custom+proxy://user:password@proxy:8080"); strings.Contains(got, "password") {
		t.Fatalf("custom URL credentials leaked: %q", got)
	}
}
