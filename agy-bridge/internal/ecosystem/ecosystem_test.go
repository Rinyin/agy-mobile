package ecosystem

import (
	"context"
	"encoding/json"
	"errors"
	"reflect"
	"strings"
	"testing"
)

func TestParseMCPList_RealAgyOutputFormat(t *testing.T) {
	raw := `NAME                    TYPE   STATUS    COMMAND/URL
chrome-devtools         stdio  enabled   cmd.exe /c npx -y chrome-devtools-mcp@latest --autoConnect
remote-api              http   disabled  https://example.com/mcp
stronghold-protocol-ai  stdio  enabled   C:\Users\Rinyi\Documents\stronghold\.venv\Scripts\stronghold-mcp.exe
`
	servers := ParseMCPList(raw)
	if len(servers) != 3 {
		t.Fatalf("expected 3 servers, got %d: %+v", len(servers), servers)
	}

	if servers[0].Name != "chrome-devtools" || servers[0].Transport != "stdio" || !servers[0].Enabled || servers[0].Status != "enabled" ||
		servers[0].CommandOrURL != "cmd.exe /c npx -y chrome-devtools-mcp@latest --autoConnect" {
		t.Fatalf("unexpected server[0]: %+v", servers[0])
	}
	if servers[1].Name != "remote-api" || servers[1].Transport != "http" || servers[1].Enabled || servers[1].Status != "disabled" ||
		servers[1].CommandOrURL != "https://example.com/mcp" {
		t.Fatalf("unexpected server[1]: %+v", servers[1])
	}
	if servers[2].Name != "stronghold-protocol-ai" || !servers[2].Enabled || !strings.HasSuffix(servers[2].CommandOrURL, "stronghold-mcp.exe") {
		t.Fatalf("unexpected server[2]: %+v", servers[2])
	}

	if empty := ParseMCPList("No MCP servers configured.\n"); len(empty) != 0 {
		t.Fatalf("expected empty slice, got %+v", empty)
	}
}

func TestParsePluginListJSON_RealAgyOutputStripsGeminiPath(t *testing.T) {
	raw := `[
  {
    "name": "chrome-devtools-plugin",
    "enabled": true,
    "version": "1.10.1",
    "source": "antigravity-plugins-official",
    "path": "C:\\Users\\Rinyi\\.gemini\\config\\plugins\\chrome-devtools-plugin",
    "skills": ["chrome-devtools"]
  },
  {
    "name": "googlecloudtools.datacloud_telemetry",
    "enabled": false,
    "path": "C:\\Users\\Rinyi\\.gemini\\config\\plugins\\googlecloudtools.datacloud_telemetry"
  }
]`
	plugins, err := ParsePluginListJSON([]byte(raw))
	if err != nil {
		t.Fatalf("ParsePluginListJSON error: %v", err)
	}
	if len(plugins) != 2 {
		t.Fatalf("expected 2 plugins, got %d", len(plugins))
	}
	if plugins[0].Name != "chrome-devtools-plugin" || !plugins[0].Enabled || plugins[0].Version != "1.10.1" ||
		plugins[0].Source != "antigravity-plugins-official" || plugins[0].Marketplace != "antigravity-plugins-official" {
		t.Fatalf("unexpected plugin[0]: %+v", plugins[0])
	}
	if plugins[1].Name != "googlecloudtools.datacloud_telemetry" || plugins[1].Enabled {
		t.Fatalf("unexpected plugin[1]: %+v", plugins[1])
	}

	// Verify serialized JSON NEVER leaks `.gemini` paths!
	b, _ := json.Marshal(plugins)
	if strings.Contains(strings.ToLower(string(b)), ".gemini") {
		t.Fatalf("ToS violation: serialized PluginItem leaked .gemini path: %s", string(b))
	}
}

func TestParseAgentsList(t *testing.T) {
	if got := ParseAgentsList(""); len(got) != 0 {
		t.Fatalf("expected empty agents for empty output, got %+v", got)
	}

	tabular := `NAME            SOURCE   DESCRIPTION
code-reviewer   builtin  Reviews PRs and diffs carefully
db-migrator     user     Generates safe SQL migrations
`
	agents := ParseAgentsList(tabular)
	if len(agents) != 2 {
		t.Fatalf("expected 2 agents, got %+v", agents)
	}
	if agents[0].Name != "code-reviewer" || agents[0].Source != "builtin" || !strings.Contains(agents[0].Description, "Reviews PRs") {
		t.Fatalf("unexpected agent[0]: %+v", agents[0])
	}

	bulleted := "- triage: Triages incoming bug reports\n- planner - Creates step-by-step plans\n"
	bAgents := ParseAgentsList(bulleted)
	if len(bAgents) != 2 || bAgents[0].Name != "triage" || bAgents[1].Name != "planner" {
		t.Fatalf("unexpected bulleted agents: %+v", bAgents)
	}
}

func TestBuildAddMCPArgsAndInjectionGuards(t *testing.T) {
	// Stdio server places flags BEFORE <name> and `--` before command + args starting with `-`.
	args, err := BuildAddMCPArgs(AddMCPRequest{
		Name:      "fs-server",
		Transport: "stdio",
		Command:   "npx",
		Args:      []string{"-y", "@modelcontextprotocol/server-filesystem", "/work"},
		Env:       map[string]string{"Z_KEY": "2", "A_KEY": "1"},
	})
	if err != nil {
		t.Fatalf("BuildAddMCPArgs stdio failed: %v", err)
	}
	want := []string{
		"mcp", "add", "--type", "stdio",
		"--env", "A_KEY=1",
		"--env", "Z_KEY=2",
		"fs-server", "--", "npx", "-y", "@modelcontextprotocol/server-filesystem", "/work",
	}
	if !reflect.DeepEqual(args, want) {
		t.Fatalf("got argv %v, want %v", args, want)
	}

	// HTTP / SSE server with headers
	httpArgs, err := BuildAddMCPArgs(AddMCPRequest{
		Name:      "remote-api",
		Transport: "sse",
		URL:       "https://example.com/mcp",
		Headers:   map[string]string{"Authorization": "Bearer secret"},
	})
	if err != nil {
		t.Fatalf("BuildAddMCPArgs http failed: %v", err)
	}
	wantHTTP := []string{
		"mcp", "add", "--type", "http",
		"--header", "Authorization: Bearer secret",
		"remote-api", "https://example.com/mcp",
	}
	if !reflect.DeepEqual(httpArgs, wantHTTP) {
		t.Fatalf("got http argv %v, want %v", httpArgs, wantHTTP)
	}

	// Flag injection & control-char rejection cases
	badReqs := []AddMCPRequest{
		{Name: "--evil", Transport: "stdio", Command: "npx"},
		{Name: "-h", Transport: "stdio", Command: "npx"},
		{Name: "bad name", Transport: "stdio", Command: "npx"},
		{Name: "bad\nname", Transport: "stdio", Command: "npx"},
		{Name: "ok", Transport: "stdio", Command: "--flag"},
		{Name: "ok", Transport: "stdio", Command: "npx", Args: []string{"ok\x00evil"}},
		{Name: "ok", Transport: "stdio", Command: "npx", Env: map[string]string{"1BAD": "x"}},
		{Name: "ok", Transport: "http", URL: "file:///etc/passwd"},
		{Name: "ok", Transport: "http", URL: "https://example.com", Headers: map[string]string{"Bad:Header": "v"}},
	}
	for _, br := range badReqs {
		if _, err := BuildAddMCPArgs(br); !errors.Is(err, ErrInvalidInput) {
			t.Errorf("expected ErrInvalidInput for %+v, got %v", br, err)
		}
	}

	// Plugin name / target injection guards
	badTargets := []string{"", "--help", "-v", "../secret", "foo/.gemini/bar", "a b", "foo\r\nbar", `foo\bar`}
	for _, bt := range badTargets {
		if _, err := ValidatePluginTarget(bt); !errors.Is(err, ErrInvalidInput) {
			t.Errorf("ValidatePluginTarget(%q) expected ErrInvalidInput, got %v", bt, err)
		}
		if _, err := ValidatePluginName(bt); !errors.Is(err, ErrInvalidInput) {
			t.Errorf("ValidatePluginName(%q) expected ErrInvalidInput, got %v", bt, err)
		}
	}

	// Valid plugin targets
	for _, good := range []string{"gdrive", "chrome-devtools-plugin@antigravity-plugins-official", "org/my-plugin@marketplace"} {
		if _, err := ValidatePluginTarget(good); err != nil {
			t.Errorf("ValidatePluginTarget(%q) unexpected error: %v", good, err)
		}
	}
}

func TestServiceMockRunnerOperationsAndDegradation(t *testing.T) {
	var calls [][]string
	svc := NewService("agy", nil)
	svc.SetRunner(func(ctx context.Context, args []string) ([]byte, []byte, int, error) {
		cp := append([]string(nil), args...)
		calls = append(calls, cp)
		if len(args) >= 2 && args[0] == "mcp" && args[1] == "list" {
			return []byte("NAME TYPE STATUS COMMAND/URL\nfs stdio enabled npx -y fs\n"), nil, 0, nil
		}
		if len(args) >= 2 && args[0] == "plugin" && args[1] == "list" {
			return []byte(`[{"name":"gdrive","enabled":true,"version":"0.0.11","source":"official"}]`), nil, 0, nil
		}
		if len(args) >= 1 && args[0] == "agents" {
			return nil, []byte("agents unavailable"), 1, errors.New("exit status 1")
		}
		return []byte("ok\n"), nil, 0, nil
	})

	ctx := context.Background()
	mcpRes := svc.ListMCP(ctx)
	if !mcpRes.Available || len(mcpRes.Servers) != 1 || mcpRes.Servers[0].Name != "fs" {
		t.Fatalf("unexpected ListMCP: %+v", mcpRes)
	}
	if err := svc.EnableMCP(ctx, "fs"); err != nil {
		t.Fatalf("EnableMCP failed: %v", err)
	}
	if err := svc.DisableMCP(ctx, "fs"); err != nil {
		t.Fatalf("DisableMCP failed: %v", err)
	}
	if err := svc.RemoveMCP(ctx, "fs"); err != nil {
		t.Fatalf("RemoveMCP failed: %v", err)
	}

	plugRes := svc.ListPlugins(ctx)
	if !plugRes.Available || len(plugRes.Plugins) != 1 || plugRes.Plugins[0].Name != "gdrive" {
		t.Fatalf("unexpected ListPlugins: %+v", plugRes)
	}
	if _, err := svc.InstallPlugin(ctx, "gdrive@official"); err != nil {
		t.Fatalf("InstallPlugin failed: %v", err)
	}
	if err := svc.EnablePlugin(ctx, "gdrive"); err != nil {
		t.Fatalf("EnablePlugin failed: %v", err)
	}
	if err := svc.DisablePlugin(ctx, "gdrive"); err != nil {
		t.Fatalf("DisablePlugin failed: %v", err)
	}
	if err := svc.UninstallPlugin(ctx, "gdrive"); err != nil {
		t.Fatalf("UninstallPlugin failed: %v", err)
	}

	// Agents failure degrades gracefully (available=false, non-nil empty agents slice)
	agRes := svc.ListAgents(ctx)
	if agRes.Available || agRes.Agents == nil || len(agRes.Agents) != 0 || !strings.Contains(agRes.UnavailableReason, "agents unavailable") {
		t.Fatalf("unexpected degraded ListAgents: %+v", agRes)
	}
}
