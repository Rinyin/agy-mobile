package ecosystem

import (
	"bytes"
	"encoding/json"
	"errors"
	"regexp"
	"strings"
)

var multiSpaceSplit = regexp.MustCompile(`\s{2,}`)

// ParseMCPList parses the tabular output of `agy mcp list`:
//
//	NAME                    TYPE   STATUS   COMMAND/URL
//	chrome-devtools         stdio  enabled  cmd.exe /c npx -y chrome-devtools-mcp@latest
func ParseMCPList(raw string) []MCPServer {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return []MCPServer{}
	}

	// Tolerate future JSON array output if agy ever emits JSON.
	if strings.HasPrefix(trimmed, "[") {
		var items []MCPServer
		if json.Unmarshal([]byte(trimmed), &items) == nil {
			if items == nil {
				return []MCPServer{}
			}
			return items
		}
	}

	servers := make([]MCPServer, 0)
	for _, rawLine := range strings.Split(raw, "\n") {
		line := strings.TrimRight(rawLine, "\r")
		trimmedLine := strings.TrimSpace(line)
		if trimmedLine == "" {
			continue
		}
		lower := strings.ToLower(trimmedLine)
		if strings.HasPrefix(lower, "no mcp servers") || strings.HasPrefix(lower, "no servers") {
			continue
		}
		// Skip header or dashed rule line.
		if isMCPHeaderLine(trimmedLine) || isSeparatorLine(trimmedLine) {
			continue
		}

		srv, ok := parseMCPTableRow(trimmedLine)
		if !ok {
			continue
		}
		srv.RawLine = trimmedLine
		servers = append(servers, srv)
	}
	return servers
}

func isMCPHeaderLine(line string) bool {
	fields := strings.Fields(strings.ToUpper(line))
	if len(fields) < 2 {
		return false
	}
	return fields[0] == "NAME" && (fields[1] == "TYPE" || fields[1] == "TRANSPORT" || fields[1] == "STATUS" || fields[1] == "COMMAND/URL")
}

func isSeparatorLine(line string) bool {
	for _, r := range line {
		if r != '-' && r != '=' && r != ' ' && r != '\t' {
			return false
		}
	}
	return true
}

func parseMCPTableRow(line string) (MCPServer, bool) {
	// Extract first 3 whitespace-delimited columns and keep the 4th column intact (preserving spaces in command/args).
	tok1, rest1 := splitFirstToken(line)
	if tok1 == "" {
		return MCPServer{}, false
	}
	if rest1 == "" {
		return MCPServer{
			Name:    tok1,
			Enabled: true,
			Status:  "enabled",
		}, true
	}

	tok2, rest2 := splitFirstToken(rest1)
	tok3, rest3 := splitFirstToken(rest2)

	t2Low := strings.ToLower(tok2)
	t3Low := strings.ToLower(tok3)

	// Canonical 4-column agy format: NAME TYPE STATUS COMMAND/URL
	if (t2Low == "stdio" || t2Low == "http" || t2Low == "sse" || t2Low == "streamable-http") && isKnownMCPStatus(t3Low) {
		return MCPServer{
			Name:         tok1,
			Transport:    t2Low,
			Status:       t3Low,
			Enabled:      isEnabledStatus(t3Low),
			CommandOrURL: strings.TrimSpace(rest3),
		}, true
	}

	// Alternative 3-column format: NAME STATUS COMMAND/URL
	if isKnownMCPStatus(t2Low) {
		cmdOrURL := strings.TrimSpace(rest2)
		transport := inferTransport(cmdOrURL)
		return MCPServer{
			Name:         tok1,
			Transport:    transport,
			Status:       t2Low,
			Enabled:      isEnabledStatus(t2Low),
			CommandOrURL: cmdOrURL,
		}, true
	}

	// Alternative 3-column format: NAME TYPE COMMAND/URL
	if t2Low == "stdio" || t2Low == "http" || t2Low == "sse" {
		return MCPServer{
			Name:         tok1,
			Transport:    t2Low,
			Status:       "enabled",
			Enabled:      true,
			CommandOrURL: strings.TrimSpace(rest2),
		}, true
	}

	// Fallback: NAME COMMAND/URL
	cmdOrURL := strings.TrimSpace(rest1)
	return MCPServer{
		Name:         tok1,
		Transport:    inferTransport(cmdOrURL),
		Status:       "enabled",
		Enabled:      true,
		CommandOrURL: cmdOrURL,
	}, true
}

func splitFirstToken(s string) (token string, remainder string) {
	s = strings.TrimLeft(s, " \t")
	if s == "" {
		return "", ""
	}
	idx := strings.IndexAny(s, " \t")
	if idx < 0 {
		return s, ""
	}
	return s[:idx], strings.TrimLeft(s[idx:], " \t")
}

func isKnownMCPStatus(s string) bool {
	switch s {
	case "enabled", "disabled", "active", "inactive", "connected", "disconnected", "error":
		return true
	default:
		return false
	}
}

func isEnabledStatus(s string) bool {
	switch s {
	case "enabled", "active", "connected":
		return true
	default:
		return false
	}
}

func inferTransport(cmdOrURL string) string {
	low := strings.ToLower(strings.TrimSpace(cmdOrURL))
	if strings.HasPrefix(low, "http://") || strings.HasPrefix(low, "https://") {
		return "http"
	}
	return "stdio"
}

// ParsePluginListJSON parses `agy plugin list --json` output into normalized PluginItem entries,
// explicitly discarding any local filesystem `path` field for strict ToS compliance.
func ParsePluginListJSON(raw []byte) ([]PluginItem, error) {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 || bytes.Equal(trimmed, []byte("null")) {
		return []PluginItem{}, nil
	}

	type rawPlugin struct {
		Name        string `json:"name"`
		Version     string `json:"version"`
		Description string `json:"description"`
		Enabled     bool   `json:"enabled"`
		Marketplace string `json:"marketplace"`
		Source      string `json:"source"`
	}

	decodeSlice := func(data []byte) ([]PluginItem, error) {
		var list []rawPlugin
		if err := json.Unmarshal(data, &list); err != nil {
			return nil, err
		}
		out := make([]PluginItem, 0, len(list))
		for _, item := range list {
			name := strings.TrimSpace(item.Name)
			if name == "" {
				continue
			}
			source := strings.TrimSpace(item.Source)
			marketplace := strings.TrimSpace(item.Marketplace)
			if marketplace == "" && source != "" {
				marketplace = source
			}
			if source == "" && marketplace != "" {
				source = marketplace
			}
			out = append(out, PluginItem{
				Name:        name,
				Version:     strings.TrimSpace(item.Version),
				Description: strings.TrimSpace(item.Description),
				Enabled:     item.Enabled,
				Marketplace: marketplace,
				Source:      source,
			})
		}
		return out, nil
	}

	// Primary format: JSON array `[ { ... } ]`
	if trimmed[0] == '[' {
		return decodeSlice(trimmed)
	}

	// Tolerate wrapped object `{ "plugins": [...] }`
	if trimmed[0] == '{' {
		var wrapper struct {
			Plugins json.RawMessage `json:"plugins"`
		}
		if err := json.Unmarshal(trimmed, &wrapper); err == nil && len(wrapper.Plugins) > 0 {
			return decodeSlice(wrapper.Plugins)
		}
	}

	// Resilient fallback: scan for embedded JSON array if non-JSON preamble appeared.
	if idx := bytes.IndexByte(trimmed, '['); idx >= 0 {
		if items, err := decodeSlice(trimmed[idx:]); err == nil {
			return items, nil
		}
	}

	return nil, errors.New("unexpected non-JSON output from agy plugin list --json")
}

// ParseAgentsList parses `agy agents` output (tolerating empty output, JSON, tabular, or bulleted lines).
func ParseAgentsList(raw string) []AgentItem {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return []AgentItem{}
	}

	// JSON array fallback if a future agy emits JSON.
	if strings.HasPrefix(trimmed, "[") {
		var items []AgentItem
		if json.Unmarshal([]byte(trimmed), &items) == nil {
			if items == nil {
				return []AgentItem{}
			}
			return items
		}
	}

	agents := make([]AgentItem, 0)
	seen := make(map[string]struct{})
	hasHeaderWithSource := false

	for _, rawLine := range strings.Split(raw, "\n") {
		line := strings.TrimSpace(strings.TrimRight(rawLine, "\r"))
		if line == "" || isSeparatorLine(line) {
			continue
		}
		lower := strings.ToLower(line)
		if strings.HasPrefix(lower, "no agents") || strings.HasPrefix(lower, "no custom agents") {
			continue
		}
		upperFields := strings.Fields(strings.ToUpper(line))
		if len(upperFields) >= 1 && upperFields[0] == "NAME" && (len(upperFields) == 1 || upperFields[1] == "DESCRIPTION" || upperFields[1] == "SOURCE" || upperFields[1] == "SCOPE") {
			if len(upperFields) >= 2 && (upperFields[1] == "SOURCE" || upperFields[1] == "SCOPE") {
				hasHeaderWithSource = true
			}
			continue
		}

		// Strip leading bullet markers (`- `, `* `)
		clean := strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(line, "- "), "* "))
		if clean == "" {
			continue
		}

		var item AgentItem
		if cols := multiSpaceSplit.Split(clean, -1); len(cols) >= 3 {
			item.Name = strings.TrimSpace(cols[0])
			if hasHeaderWithSource {
				item.Source = strings.TrimSpace(cols[1])
				item.Description = strings.TrimSpace(strings.Join(cols[2:], " "))
			} else {
				item.Description = strings.TrimSpace(cols[1])
				item.Source = strings.TrimSpace(cols[2])
			}
		} else if len(cols) == 2 {
			item.Name = strings.TrimSpace(cols[0])
			item.Description = strings.TrimSpace(cols[1])
		} else if name, desc, ok := strings.Cut(clean, " - "); ok {
			item.Name = strings.TrimSpace(name)
			item.Description = strings.TrimSpace(desc)
		} else if name, desc, ok := strings.Cut(clean, ": "); ok {
			item.Name = strings.TrimSpace(name)
			item.Description = strings.TrimSpace(desc)
		} else {
			item.Name = clean
		}

		if item.Name == "" {
			continue
		}
		key := strings.ToLower(item.Name)
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		agents = append(agents, item)
	}
	return agents
}
