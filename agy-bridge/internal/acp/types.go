package acp

import (
	"encoding/json"
	"math"
	"strconv"
	"strings"
	"time"
)

const (
	ClientName    = "agy-mobile-bridge"
	ClientVersion = "1.0.0"
	ProtocolVer   = 1

	// EffectiveMaxContextWindow is Antigravity's real forced-compaction context ceiling
	// (512 KiB = 524,288 tokens), even when upstream ACP reports a 1M (1,048,576) window.
	EffectiveMaxContextWindow int64 = 512 * 1024
)

// InitializeParams is sent during ACP handshake.
// Strict ToS compliance: authentic clientInfo and empty clientCapabilities.
type InitializeParams struct {
	ProtocolVersion    int            `json:"protocolVersion"`
	ClientInfo         ClientInfo     `json:"clientInfo"`
	ClientCapabilities map[string]any `json:"clientCapabilities"`
}

type ClientInfo struct {
	Name    string `json:"name"`
	Version string `json:"version"`
}

type AgentInfo struct {
	Name    string `json:"name"`
	Version string `json:"version"`
}

type PromptCapabilities struct {
	Image           bool `json:"image"`
	Audio           bool `json:"audio"`
	EmbeddedContext bool `json:"embeddedContext"`
}

type InitializeResult struct {
	ProtocolVersion   int               `json:"protocolVersion"`
	AgentInfo         AgentInfo         `json:"agentInfo"`
	AgentCapabilities AgentCapabilities `json:"agentCapabilities"`
	AuthMethods       []json.RawMessage `json:"authMethods,omitempty"`
}

type AgentCapabilities struct {
	LoadSession        bool               `json:"loadSession"`
	PromptCapabilities PromptCapabilities `json:"promptCapabilities"`
}

// UnmarshalJSON tolerates both camelCase and snake_case ACP fields.
func (r *InitializeResult) UnmarshalJSON(data []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	if v, ok := firstRaw(raw, "protocolVersion", "protocol_version"); ok {
		_ = json.Unmarshal(v, &r.ProtocolVersion)
	}
	if v, ok := firstRaw(raw, "agentInfo", "agent_info"); ok {
		_ = json.Unmarshal(v, &r.AgentInfo)
	}
	if v, ok := firstRaw(raw, "agentCapabilities", "agent_capabilities"); ok {
		var capsMap map[string]json.RawMessage
		if json.Unmarshal(v, &capsMap) == nil {
			if ls, ok := firstRaw(capsMap, "loadSession", "load_session"); ok {
				_ = json.Unmarshal(ls, &r.AgentCapabilities.LoadSession)
			}
			if pc, ok := firstRaw(capsMap, "promptCapabilities", "prompt_capabilities"); ok {
				var pcMap map[string]json.RawMessage
				if json.Unmarshal(pc, &pcMap) == nil {
					if img, ok := firstRaw(pcMap, "image"); ok {
						_ = json.Unmarshal(img, &r.AgentCapabilities.PromptCapabilities.Image)
					}
					if aud, ok := firstRaw(pcMap, "audio"); ok {
						_ = json.Unmarshal(aud, &r.AgentCapabilities.PromptCapabilities.Audio)
					}
					if ec, ok := firstRaw(pcMap, "embeddedContext", "embedded_context"); ok {
						_ = json.Unmarshal(ec, &r.AgentCapabilities.PromptCapabilities.EmbeddedContext)
					}
				}
			}
		}
	}
	if v, ok := firstRaw(raw, "authMethods", "auth_methods"); ok {
		_ = json.Unmarshal(v, &r.AuthMethods)
	}
	return nil
}

// SessionListItem represents one entry returned by `session/list`.
type SessionListItem struct {
	SessionID string
	Cwd       string
	Title     string
	UpdatedAt time.Time
	Pool      string // owning ACP pool ("standard" or "appdir:<dir>")
}

func (s *SessionListItem) UnmarshalJSON(data []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	s.SessionID = extractString(raw, "sessionId", "session_id", "id")
	s.Cwd = extractString(raw, "cwd", "workingDirectory", "working_directory")
	s.Title = extractString(raw, "title", "name")
	s.UpdatedAt = ParseACPTimestamp(extractString(raw, "updatedAt", "updated_at"))
	return nil
}

// ParseACPTimestamp safely parses ISO-8601 timestamps from ACP, treating Go's zero time
// ("0001-01-01T00:00:00Z") or anything <= Unix epoch as zero time.
func ParseACPTimestamp(s string) time.Time {
	s = strings.TrimSpace(s)
	if s == "" {
		return time.Time{}
	}
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339} {
		if t, err := time.Parse(layout, s); err == nil {
			if t.Year() <= 1970 {
				return time.Time{}
			}
			return t.UTC()
		}
	}
	return time.Time{}
}

// ConfigOptionChoice is serialized for REST/WS aligned with Android `ConfigOptionChoice`.
type ConfigOptionChoice struct {
	Value       string `json:"value"`
	Label       string `json:"label"`
	Description string `json:"description,omitempty"`
}

func (c *ConfigOptionChoice) UnmarshalJSON(data []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	c.Value = extractString(raw, "value", "id")
	c.Label = extractString(raw, "label", "name")
	if c.Label == "" {
		c.Label = c.Value
	}
	c.Description = extractString(raw, "description")
	return nil
}

// ConfigOption represents a dynamic ACP session config option (model, thought_level, mode).
type ConfigOption struct {
	ID           string               `json:"id"`
	Name         string               `json:"name"`
	Category     string               `json:"category,omitempty"`
	Type         string               `json:"type,omitempty"`
	CurrentValue string               `json:"current_value"`
	Options      []ConfigOptionChoice `json:"options"`
}

func (o *ConfigOption) UnmarshalJSON(data []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	o.ID = extractString(raw, "id", "configId", "config_id")
	o.Name = extractString(raw, "name", "label")
	if o.Name == "" {
		o.Name = o.ID
	}
	o.Category = extractString(raw, "category")
	o.Type = extractString(raw, "type")
	o.CurrentValue = extractString(raw, "currentValue", "current_value", "value")
	if v, ok := firstRaw(raw, "options", "values", "choices"); ok {
		_ = json.Unmarshal(v, &o.Options)
	}
	if o.Options == nil {
		o.Options = []ConfigOptionChoice{}
	}
	return nil
}

// ModeOption represents an execution mode returned by ACP (`default`, `accept-edits`, `auto`, `plan`).
type ModeOption struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Description string `json:"description,omitempty"`
}

func (m *ModeOption) UnmarshalJSON(data []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	m.ID = extractString(raw, "id", "modeId", "mode_id")
	m.Name = extractString(raw, "name", "label")
	if m.Name == "" {
		m.Name = m.ID
	}
	m.Description = extractString(raw, "description")
	return nil
}

// QuotaTier represents the account subscription tier returned in ACP `_meta.antigravity.tier`.
type QuotaTier struct {
	Name       string `json:"name"`
	ID         string `json:"id"`
	UpgradeURI string `json:"upgrade_uri"`
}

// AvailableCommand represents a slash command exposed via ACP `available_commands_update`.
type AvailableCommand struct {
	Name        string `json:"name"`
	Description string `json:"description"`
}

// SessionMeta holds normalized metadata returned by session/new, session/load, session/resume, or config changes.
type SessionMeta struct {
	SessionID            string             `json:"session_id"`
	ConfigOptions        []ConfigOption     `json:"config_options"`
	Modes                []ModeOption       `json:"modes"`
	CurrentModeID        string             `json:"current_mode_id,omitempty"`
	CurrentModel         string             `json:"model,omitempty"`
	CurrentThinkingLevel string             `json:"thinking_level,omitempty"`
	Tier                 *QuotaTier         `json:"tier,omitempty"`
	AvailableCommands    []AvailableCommand `json:"available_commands,omitempty"`
}

type SessionConfigTemplate struct {
	ConfigOptions []ConfigOption `json:"config_options"`
	Modes         []ModeOption   `json:"modes"`
	CurrentModeID string         `json:"current_mode_id,omitempty"`
}

func parseSessionMetaRaw(raw map[string]json.RawMessage) SessionMeta {
	meta := SessionMeta{
		SessionID:     extractString(raw, "sessionId", "session_id", "id"),
		ConfigOptions: []ConfigOption{},
		Modes:         []ModeOption{},
	}

	if v, ok := firstRaw(raw, "configOptions", "config_options"); ok {
		_ = json.Unmarshal(v, &meta.ConfigOptions)
	}
	if v, ok := firstRaw(raw, "modes"); ok {
		var modesObj map[string]json.RawMessage
		if json.Unmarshal(v, &modesObj) == nil {
			meta.CurrentModeID = extractString(modesObj, "currentModeId", "current_mode_id")
			if av, ok := firstRaw(modesObj, "availableModes", "available_modes"); ok {
				_ = json.Unmarshal(av, &meta.Modes)
			}
		} else {
			_ = json.Unmarshal(v, &meta.Modes)
		}
	}
	if meta.CurrentModeID == "" {
		meta.CurrentModeID = extractString(raw, "currentModeId", "current_mode_id")
	}

	// Fallback if modes wasn't populated separately but exists inside configOptions.
	if len(meta.Modes) == 0 {
		for _, opt := range meta.ConfigOptions {
			if strings.EqualFold(opt.ID, "mode") || strings.EqualFold(opt.Category, "mode") {
				for _, ch := range opt.Options {
					meta.Modes = append(meta.Modes, ModeOption{
						ID:          ch.Value,
						Name:        ch.Label,
						Description: ch.Description,
					})
				}
				if meta.CurrentModeID == "" {
					meta.CurrentModeID = opt.CurrentValue
				}
			}
		}
	}

	// Extract current model / thinking level / mode from configOptions (preferred) or models fallback.
	for _, opt := range meta.ConfigOptions {
		switch {
		case IsModelConfigOption(opt):
			meta.CurrentModel = opt.CurrentValue
		case IsThinkingConfigOption(opt):
			meta.CurrentThinkingLevel = opt.CurrentValue
		case strings.EqualFold(opt.ID, "mode") || strings.EqualFold(opt.Category, "mode"):
			if opt.CurrentValue != "" {
				meta.CurrentModeID = opt.CurrentValue
			}
		}
	}
	if meta.CurrentModel == "" {
		if v, ok := firstRaw(raw, "models"); ok {
			var modelsObj map[string]json.RawMessage
			if json.Unmarshal(v, &modelsObj) == nil {
				meta.CurrentModel = extractString(modelsObj, "currentModelId", "current_model_id")
			}
		}
	}

	meta.Tier = parseQuotaTierRaw(raw)

	return meta
}

func parseQuotaTierRaw(raw map[string]json.RawMessage) *QuotaTier {
	metaRaw, ok := firstRaw(raw, "_meta", "meta")
	if !ok {
		return nil
	}
	var metaMap map[string]json.RawMessage
	if json.Unmarshal(metaRaw, &metaMap) != nil {
		return nil
	}
	agRaw, ok := firstRaw(metaMap, "antigravity")
	if !ok {
		return nil
	}
	var agMap map[string]json.RawMessage
	if json.Unmarshal(agRaw, &agMap) != nil {
		return nil
	}
	tierRaw, ok := firstRaw(agMap, "tier")
	if !ok {
		return nil
	}
	var tierMap map[string]json.RawMessage
	if json.Unmarshal(tierRaw, &tierMap) != nil {
		return nil
	}
	tier := &QuotaTier{
		Name:       extractString(tierMap, "name"),
		ID:         extractString(tierMap, "id"),
		UpgradeURI: extractString(tierMap, "upgradeUri", "upgrade_uri"),
	}
	if tier.Name == "" && tier.ID == "" && tier.UpgradeURI == "" {
		return nil
	}
	return tier
}

// IsModelConfigOption reports whether opt represents the ACP model selector.
func IsModelConfigOption(opt ConfigOption) bool {
	return strings.EqualFold(strings.TrimSpace(opt.Category), "model") ||
		strings.EqualFold(strings.TrimSpace(opt.ID), "model")
}

// IsThinkingConfigOption reports whether opt represents the ACP thinking-intensity selector.
// Official `agy acp` emits category/id "thought_level"; known aliases are matched flexibly
// for forward compatibility.
func IsThinkingConfigOption(opt ConfigOption) bool {
	return isThinkingConfigKey(opt.Category) || isThinkingConfigKey(opt.ID)
}

func isThinkingConfigKey(key string) bool {
	switch strings.ToLower(strings.TrimSpace(key)) {
	case "thought_level", "thinking_level", "thinking", "reasoning_effort", "thinking_budget":
		return true
	default:
		return false
	}
}

// FindModelOption returns a pointer to the model ConfigOption in SessionMeta, if present.
func (m *SessionMeta) FindModelOption() *ConfigOption {
	if m == nil {
		return nil
	}
	for i := range m.ConfigOptions {
		if IsModelConfigOption(m.ConfigOptions[i]) {
			return &m.ConfigOptions[i]
		}
	}
	return nil
}

// FindThinkingOption returns a pointer to the thinking-intensity ConfigOption in SessionMeta, if present.
func (m *SessionMeta) FindThinkingOption() *ConfigOption {
	if m == nil {
		return nil
	}
	for i := range m.ConfigOptions {
		if IsThinkingConfigOption(m.ConfigOptions[i]) {
			return &m.ConfigOptions[i]
		}
	}
	return nil
}

// MatchConfigOptionValue checks whether desired matches one of the choices offered by opt,
// returning the exact canonical choice value emitted by `agy acp`.
func MatchConfigOptionValue(opt *ConfigOption, desired string) (string, bool) {
	if opt == nil {
		return "", false
	}
	want := strings.TrimSpace(desired)
	if want == "" {
		return "", false
	}
	for _, ch := range opt.Options {
		if ch.Value == want {
			return ch.Value, true
		}
	}
	for _, ch := range opt.Options {
		if strings.EqualFold(strings.TrimSpace(ch.Value), want) {
			return ch.Value, true
		}
	}
	return "", false
}

// ThinkingConfigID returns the actual ACP configId for thinking level in this session
// (ACP v1.5.14 uses "thought_level").
func (m *SessionMeta) ThinkingConfigID() string {
	if opt := m.FindThinkingOption(); opt != nil && strings.TrimSpace(opt.ID) != "" {
		return opt.ID
	}
	return "thought_level"
}

// ModelConfigID returns the actual ACP configId for model in this session.
func (m *SessionMeta) ModelConfigID() string {
	if opt := m.FindModelOption(); opt != nil && strings.TrimSpace(opt.ID) != "" {
		return opt.ID
	}
	return "model"
}

// PromptBlock represents one content item in ACP `session/prompt` params.prompt.
type PromptBlock struct {
	Type     string            `json:"type"`
	Text     string            `json:"text,omitempty"`
	Data     string            `json:"data,omitempty"`
	MimeType string            `json:"mimeType,omitempty"`
	Resource *EmbeddedResource `json:"resource,omitempty"`
}

type EmbeddedResource struct {
	URI      string `json:"uri"`
	MimeType string `json:"mimeType,omitempty"`
	Text     string `json:"text,omitempty"`
}

// PromptUsage captures turn token breakdown returned in `session/prompt` result.usage.
type PromptUsage struct {
	InputTokens       int64 `json:"input_tokens"`
	OutputTokens      int64 `json:"output_tokens"`
	CachedReadTokens  int64 `json:"cached_read_tokens"`
	CachedWriteTokens int64 `json:"cached_write_tokens"`
	ThoughtTokens     int64 `json:"thought_tokens"`
	TotalTokens       int64 `json:"total_tokens"`
}

// UnmarshalJSON tolerates both camelCase and snake_case ACP usage keys.
func (u *PromptUsage) UnmarshalJSON(data []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	u.InputTokens = extractInt64(raw, "inputTokens", "input_tokens")
	u.OutputTokens = extractInt64(raw, "outputTokens", "output_tokens")
	u.CachedReadTokens = extractInt64(raw, "cachedReadTokens", "cached_read_tokens")
	u.CachedWriteTokens = extractInt64(raw, "cachedWriteTokens", "cached_write_tokens")
	u.ThoughtTokens = extractInt64(raw, "thoughtTokens", "thought_tokens")
	u.TotalTokens = extractInt64(raw, "totalTokens", "total_tokens")
	return nil
}

// UsageUpdate captures normalized context window occupancy from `session/update` (`usage_update`).
type UsageUpdate struct {
	UsedTokens           int64   `json:"used_tokens"`
	ContextWindowSize    int64   `json:"context_window_size"`
	RawContextWindowSize int64   `json:"raw_context_window_size,omitempty"`
	UsagePercent         float64 `json:"usage_percent"`
}

// PromptResult represents the final response from `session/prompt`.
type PromptResult struct {
	StopReason string       `json:"stop_reason"`
	Usage      *PromptUsage `json:"usage,omitempty"`
}

func (r *PromptResult) UnmarshalJSON(data []byte) error {
	var raw map[string]json.RawMessage
	if err := json.Unmarshal(data, &raw); err != nil {
		return err
	}
	r.StopReason = extractString(raw, "stopReason", "stop_reason")
	if v, ok := firstRaw(raw, "usage"); ok {
		var u PromptUsage
		if err := json.Unmarshal(v, &u); err == nil {
			r.Usage = &u
		}
	}
	return nil
}

// ToolRawData preserves full untruncated tool call/update fields for downstream
// structured extractors (e.g., agentviz subagent & swarm tracking) without bloating chat payloads.
type ToolRawData struct {
	ToolCallID  string
	ToolName    string
	Title       string
	Status      string
	RawInput    json.RawMessage
	RawOutput   json.RawMessage
	ContentText string
	Meta        json.RawMessage
	Locations   []string
}

// NormalizedUpdate is the result of parsing an ACP `session/update` notification.
type NormalizedUpdate struct {
	SessionID string
	Kind      string
	// EmitEvent indicates whether this update should be persisted to SQLite & broadcast over WS.
	EmitEvent bool
	Payload   map[string]any

	// Side-channel metadata updates for SQLite session state.
	SessionTitle      string
	ConfigOptions     []ConfigOption
	CurrentModeID     string
	ModelValue        string
	ThinkingValue     string
	HasConfigDelta    bool
	Usage             *UsageUpdate
	ToolRaw           *ToolRawData
	AvailableCommands []AvailableCommand
	CommandsRev       uint64
	OriginClient      *RPCClient
	PoolGeneration    uint64
}

// NormalizeSessionUpdate parses an ACP `session/update` notification payload
// (tolerating camelCase & snake_case) into our Section 4.3 event format.
func NormalizeSessionUpdate(paramsRaw json.RawMessage) (*NormalizedUpdate, bool) {
	var params map[string]json.RawMessage
	if err := json.Unmarshal(paramsRaw, &params); err != nil {
		return nil, false
	}

	sessionID := extractString(params, "sessionId", "session_id")
	updateRaw, ok := firstRaw(params, "update")
	if !ok {
		return nil, false
	}
	var upd map[string]json.RawMessage
	if err := json.Unmarshal(updateRaw, &upd); err != nil {
		return nil, false
	}

	discriminator := strings.ToLower(extractString(upd, "sessionUpdate", "session_update", "type", "kind"))
	if discriminator == "" {
		return nil, false
	}

	res := &NormalizedUpdate{SessionID: sessionID}

	switch discriminator {
	case "agent_message_chunk", "message_chunk":
		text := extractUpdateContentText(upd)
		if text == "" {
			return res, true
		}
		res.Kind = "message_chunk"
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind": "message_chunk",
			"text": text,
		}
		return res, true

	case "agent_thought_chunk", "thought_chunk":
		text := extractUpdateContentText(upd)
		if text == "" {
			return res, true
		}
		res.Kind = "thought_chunk"
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind": "thought_chunk",
			"text": text,
		}
		return res, true

	case "user_message_chunk":
		text := extractUpdateContentText(upd)
		if text == "" {
			return res, true
		}
		res.Kind = "user_message_chunk"
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind": "user_message_chunk",
			"text": text,
		}
		return res, true

	case "tool_call":
		toolCallID := extractString(upd, "toolCallId", "tool_call_id", "callId", "call_id", "id")
		toolName := extractString(upd, "toolName", "tool_name", "name", "kind")
		title := extractString(upd, "title")
		status := defaultString(normalizeToolStatus(extractString(upd, "status")), "running")
		if toolName == "" {
			toolName = title
		}
		payload := map[string]any{
			"kind":         "tool_call",
			"tool_call_id": toolCallID,
			"tool_name":    toolName,
			"title":        title,
			"status":       status,
		}
		var rawInputCopy json.RawMessage
		if rawIn, ok := firstRaw(upd, "rawInput", "raw_input", "args", "input", "arguments"); ok {
			rawInputCopy = append(json.RawMessage(nil), rawIn...)
			payload["input_summary"] = summarizeRawJSON(rawIn, 400)
		}
		var rawOutputCopy json.RawMessage
		if rawOut, ok := firstRaw(upd, "rawOutput", "raw_output", "output", "result"); ok {
			rawOutputCopy = append(json.RawMessage(nil), rawOut...)
		}
		var metaCopy json.RawMessage
		if rawMeta, ok := firstRaw(upd, "_meta", "meta"); ok {
			metaCopy = append(json.RawMessage(nil), rawMeta...)
		}
		locations := extractToolLocations(upd)
		fullOut := extractFullToolOutput(upd)
		if outText := extractToolOutput(upd); outText != "" {
			payload["output"] = outText
		}
		if diff := extractDiffPreview(upd); diff != "" {
			payload["diff_preview"] = diff
		}
		res.Kind = "tool_call"
		res.EmitEvent = true
		res.Payload = payload
		res.ToolRaw = &ToolRawData{
			ToolCallID:  toolCallID,
			ToolName:    toolName,
			Title:       title,
			Status:      status,
			RawInput:    rawInputCopy,
			RawOutput:   rawOutputCopy,
			ContentText: fullOut,
			Meta:        metaCopy,
			Locations:   locations,
		}
		return res, true

	case "tool_call_update":
		toolCallID := extractString(upd, "toolCallId", "tool_call_id", "callId", "call_id", "id")
		toolName := extractString(upd, "toolName", "tool_name", "name")
		title := extractString(upd, "title")
		status := normalizeToolStatus(extractString(upd, "status"))
		var rawInputCopy json.RawMessage
		if rawIn, ok := firstRaw(upd, "rawInput", "raw_input", "args", "input", "arguments"); ok {
			rawInputCopy = append(json.RawMessage(nil), rawIn...)
		}
		var rawOutputCopy json.RawMessage
		if rawOut, ok := firstRaw(upd, "rawOutput", "raw_output", "output", "result"); ok {
			rawOutputCopy = append(json.RawMessage(nil), rawOut...)
		}
		var metaCopy json.RawMessage
		if rawMeta, ok := firstRaw(upd, "_meta", "meta"); ok {
			metaCopy = append(json.RawMessage(nil), rawMeta...)
		}
		locations := extractToolLocations(upd)
		fullOut := extractFullToolOutput(upd)
		outText := extractToolOutput(upd)
		diff := extractDiffPreview(upd)
		if !isTerminalToolStatus(status) && hasNonEmptyToolOutput(rawOutputCopy, fullOut, outText, diff) {
			status = "completed"
		}
		payload := map[string]any{
			"kind":         "tool_call_update",
			"tool_call_id": toolCallID,
			"tool_name":    toolName,
			"title":        title,
			"status":       status,
		}
		if outText != "" {
			payload["output"] = outText
		}
		if diff != "" {
			payload["diff_preview"] = diff
		}
		res.Kind = "tool_call_update"
		res.EmitEvent = true
		res.Payload = payload
		res.ToolRaw = &ToolRawData{
			ToolCallID:  toolCallID,
			ToolName:    toolName,
			Title:       title,
			Status:      status,
			RawInput:    rawInputCopy,
			RawOutput:   rawOutputCopy,
			ContentText: fullOut,
			Meta:        metaCopy,
			Locations:   locations,
		}
		return res, true

	case "plan":
		steps := extractPlanSteps(upd)
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind":  "plan",
			"steps": steps,
		}
		return res, true

	case "diff":
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind":         "diff",
			"path":         extractString(upd, "path", "filePath", "file_path"),
			"unified_diff": extractString(upd, "unifiedDiff", "unified_diff", "diff", "patch"),
		}
		return res, true

	case "config_option_update", "config_update":
		var opts []ConfigOption
		if v, ok := firstRaw(upd, "configOptions", "config_options"); ok {
			_ = json.Unmarshal(v, &opts)
		}
		meta := SessionMeta{ConfigOptions: opts}
		for _, opt := range opts {
			switch {
			case IsModelConfigOption(opt):
				res.ModelValue = opt.CurrentValue
			case IsThinkingConfigOption(opt):
				res.ThinkingValue = opt.CurrentValue
			case strings.EqualFold(opt.ID, "mode") || strings.EqualFold(opt.Category, "mode"):
				res.CurrentModeID = opt.CurrentValue
			}
		}
		res.ConfigOptions = meta.ConfigOptions
		res.HasConfigDelta = true
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind":            "config_update",
			"config_options":  opts,
			"model":           res.ModelValue,
			"thinking_level":  res.ThinkingValue,
			"mode":            res.CurrentModeID,
			"current_mode_id": res.CurrentModeID,
		}
		return res, true

	case "current_mode_update":
		modeID := extractString(upd, "currentModeId", "current_mode_id", "modeId", "mode_id", "mode")
		res.CurrentModeID = modeID
		res.HasConfigDelta = modeID != ""
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind":            "config_update",
			"mode":            modeID,
			"current_mode_id": modeID,
		}
		return res, true

	case "session_info_update":
		res.Kind = "session_info_update"
		res.SessionTitle = extractString(upd, "title")
		// Side-channel DB title update; no need to spam chat event log.
		res.EmitEvent = false
		return res, true

	case "usage_update":
		used := extractInt64(upd, "used", "usedTokens", "used_tokens")
		rawSize := extractInt64(upd, "size", "contextWindowSize", "context_window_size", "limit", "maxTokens", "max_tokens")
		if used == 0 && rawSize == 0 {
			if nestedRaw, ok := firstRaw(upd, "usage"); ok {
				var nested map[string]json.RawMessage
				if json.Unmarshal(nestedRaw, &nested) == nil {
					used = extractInt64(nested, "used", "usedTokens", "used_tokens")
					rawSize = extractInt64(nested, "size", "contextWindowSize", "context_window_size", "limit", "maxTokens", "max_tokens")
				}
			}
		}
		effectiveSize := rawSize
		var preservedRawSize int64
		if rawSize > EffectiveMaxContextWindow {
			preservedRawSize = rawSize
			effectiveSize = EffectiveMaxContextWindow
		}
		var pct float64
		if effectiveSize > 0 && used > 0 {
			pct = math.Round((float64(used)/float64(effectiveSize))*10000) / 100
			if pct > 100 {
				pct = 100
			}
		}
		res.Kind = "usage_update"
		res.Usage = &UsageUpdate{
			UsedTokens:           used,
			ContextWindowSize:    effectiveSize,
			RawContextWindowSize: preservedRawSize,
			UsagePercent:         pct,
		}
		res.EmitEvent = true
		usageMap := map[string]any{
			"used_tokens":         used,
			"context_window_size": effectiveSize,
			"usage_percent":       pct,
		}
		payload := map[string]any{
			"kind":                "usage_update",
			"used_tokens":         used,
			"context_window_size": effectiveSize,
			"usage_percent":       pct,
			"usage":               usageMap,
		}
		if preservedRawSize > 0 {
			usageMap["raw_context_window_size"] = preservedRawSize
			payload["raw_context_window_size"] = preservedRawSize
		}
		res.Payload = payload
		return res, true

	case "available_commands_update":
		cmds := extractAvailableCommands(upd)
		res.Kind = "available_commands"
		res.AvailableCommands = cmds
		res.EmitEvent = true
		res.Payload = map[string]any{
			"kind":     "available_commands",
			"commands": cmds,
		}
		return res, true

	default:
		// Unknown future update type: do not crash, ignore gracefully.
		res.EmitEvent = false
		return res, false
	}
}

// NormalizeAvailableCommands trims command names and descriptions, strips a single
// leading '/', omits blank names, and deduplicates case-insensitively in order.
func NormalizeAvailableCommands(raw []AvailableCommand) []AvailableCommand {
	cmds := make([]AvailableCommand, 0, len(raw))
	seen := make(map[string]struct{}, len(raw))
	for _, it := range raw {
		name := strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(it.Name), "/"))
		if name == "" {
			continue
		}
		key := strings.ToLower(name)
		if _, dup := seen[key]; dup {
			continue
		}
		seen[key] = struct{}{}
		cmds = append(cmds, AvailableCommand{
			Name:        name,
			Description: strings.TrimSpace(it.Description),
		})
	}
	return cmds
}

func extractAvailableCommands(upd map[string]json.RawMessage) []AvailableCommand {
	rawList, ok := firstRaw(upd, "availableCommands", "available_commands", "commands")
	if !ok {
		return []AvailableCommand{}
	}
	var items []map[string]json.RawMessage
	if err := json.Unmarshal(rawList, &items); err != nil {
		return []AvailableCommand{}
	}
	parsed := make([]AvailableCommand, 0, len(items))
	for _, it := range items {
		parsed = append(parsed, AvailableCommand{
			Name:        extractString(it, "name", "command", "id"),
			Description: extractString(it, "description", "summary", "hint"),
		})
	}
	return NormalizeAvailableCommands(parsed)
}

func normalizeToolStatus(raw string) string {
	switch strings.ToLower(strings.TrimSpace(raw)) {
	case "":
		return ""
	case "completed", "complete", "done", "success", "succeeded", "ok", "finished":
		return "completed"
	case "failed", "failure", "error", "errored", "cancelled", "canceled", "aborted", "denied", "rejected":
		return "failed"
	case "running", "in_progress", "in-progress", "started", "working":
		return "running"
	case "pending", "queued", "waiting_permission":
		return "pending"
	default:
		return strings.ToLower(strings.TrimSpace(raw))
	}
}

func isTerminalToolStatus(status string) bool {
	return status == "completed" || status == "failed"
}

func hasNonEmptyToolOutput(rawOutput json.RawMessage, fullOut, outText, diff string) bool {
	if isMeaningfulOutputString(outText) || isMeaningfulOutputString(fullOut) || strings.TrimSpace(diff) != "" {
		return true
	}
	return isMeaningfulOutputString(string(rawOutput))
}

func isMeaningfulOutputString(s string) bool {
	trimmed := strings.TrimSpace(s)
	if len(trimmed) >= 2 && trimmed[0] == '"' && trimmed[len(trimmed)-1] == '"' {
		var unquoted string
		if json.Unmarshal([]byte(trimmed), &unquoted) == nil {
			trimmed = strings.TrimSpace(unquoted)
		}
	}
	return trimmed != "" && trimmed != "null" && trimmed != `""` && trimmed != "{}" && trimmed != "[]"
}

func extractUpdateContentText(upd map[string]json.RawMessage) string {
	if cRaw, ok := firstRaw(upd, "content"); ok {
		var cObj map[string]json.RawMessage
		if json.Unmarshal(cRaw, &cObj) == nil {
			if t := extractString(cObj, "text", "delta"); t != "" {
				return t
			}
		}
		var s string
		if json.Unmarshal(cRaw, &s) == nil && s != "" {
			return s
		}
	}
	return extractString(upd, "text", "delta")
}

func extractToolOutput(upd map[string]json.RawMessage) string {
	if rawOut, ok := firstRaw(upd, "rawOutput", "raw_output", "output", "result"); ok {
		var s string
		if json.Unmarshal(rawOut, &s) == nil {
			return s
		}
		return summarizeRawJSON(rawOut, 4000)
	}
	return extractContentArrayText(upd)
}

func extractFullToolOutput(upd map[string]json.RawMessage) string {
	if t := extractContentArrayText(upd); t != "" {
		return t
	}
	if rawOut, ok := firstRaw(upd, "rawOutput", "raw_output", "output", "result"); ok {
		var s string
		if json.Unmarshal(rawOut, &s) == nil {
			return s
		}
		return strings.TrimSpace(string(rawOut))
	}
	return ""
}

func extractToolLocations(upd map[string]json.RawMessage) []string {
	locRaw, ok := firstRaw(upd, "locations")
	if !ok {
		return nil
	}
	var items []map[string]json.RawMessage
	if json.Unmarshal(locRaw, &items) == nil && len(items) > 0 {
		out := make([]string, 0, len(items))
		for _, it := range items {
			if p := strings.TrimSpace(extractString(it, "path", "uri", "filePath", "file_path")); p != "" {
				out = append(out, p)
			}
		}
		if len(out) > 0 {
			return out
		}
	}
	var strItems []string
	if json.Unmarshal(locRaw, &strItems) == nil && len(strItems) > 0 {
		out := make([]string, 0, len(strItems))
		for _, s := range strItems {
			if trimmed := strings.TrimSpace(s); trimmed != "" {
				out = append(out, trimmed)
			}
		}
		if len(out) > 0 {
			return out
		}
	}
	return nil
}

func extractContentArrayText(upd map[string]json.RawMessage) string {
	if contentRaw, ok := firstRaw(upd, "content"); ok {
		var items []map[string]json.RawMessage
		if json.Unmarshal(contentRaw, &items) == nil {
			var parts []string
			for _, it := range items {
				if sub, ok := firstRaw(it, "content"); ok {
					var subObj map[string]json.RawMessage
					if json.Unmarshal(sub, &subObj) == nil {
						if t := extractString(subObj, "text"); t != "" {
							parts = append(parts, t)
						} else if resRaw, ok := firstRaw(subObj, "resource"); ok {
							var resObj map[string]json.RawMessage
							if json.Unmarshal(resRaw, &resObj) == nil {
								if rt := extractString(resObj, "text", "uri"); rt != "" {
									parts = append(parts, rt)
								}
							}
						}
					}
				} else if resRaw, ok := firstRaw(it, "resource"); ok {
					var resObj map[string]json.RawMessage
					if json.Unmarshal(resRaw, &resObj) == nil {
						if rt := extractString(resObj, "text", "uri"); rt != "" {
							parts = append(parts, rt)
						}
					}
				} else if t := extractString(it, "text", "newText", "new_text"); t != "" {
					parts = append(parts, t)
				}
			}
			if len(parts) > 0 {
				return strings.Join(parts, "\n")
			}
		}
		var singleObj map[string]json.RawMessage
		if json.Unmarshal(contentRaw, &singleObj) == nil {
			if t := extractString(singleObj, "text"); t != "" {
				return t
			}
		}
		var s string
		if json.Unmarshal(contentRaw, &s) == nil && s != "" {
			return s
		}
	}
	return ""
}

func extractDiffPreview(upd map[string]json.RawMessage) string {
	if d := extractString(upd, "diffPreview", "diff_preview", "diff", "unifiedDiff", "unified_diff"); d != "" {
		return d
	}
	if contentRaw, ok := firstRaw(upd, "content"); ok {
		var items []map[string]json.RawMessage
		if json.Unmarshal(contentRaw, &items) == nil {
			for _, it := range items {
				if strings.EqualFold(extractString(it, "type"), "diff") {
					if d := extractString(it, "diff", "patch", "newText"); d != "" {
						return d
					}
				}
			}
		}
	}
	return ""
}

func extractPlanSteps(upd map[string]json.RawMessage) []map[string]string {
	steps := make([]map[string]string, 0)
	rawList, ok := firstRaw(upd, "entries", "steps", "plan")
	if !ok {
		return steps
	}
	var items []map[string]json.RawMessage
	if err := json.Unmarshal(rawList, &items); err != nil {
		return steps
	}
	for i, it := range items {
		id := extractString(it, "id")
		if id == "" {
			id = strconv.Itoa(i + 1)
		}
		title := extractString(it, "content", "title", "description", "step")
		status := defaultString(extractString(it, "status"), "pending")
		steps = append(steps, map[string]string{
			"id":     id,
			"title":  title,
			"status": status,
		})
	}
	return steps
}

func firstRaw(m map[string]json.RawMessage, keys ...string) (json.RawMessage, bool) {
	for _, k := range keys {
		if v, ok := m[k]; ok && len(v) > 0 && string(v) != "null" {
			return v, true
		}
	}
	return nil, false
}

func extractString(m map[string]json.RawMessage, keys ...string) string {
	for _, k := range keys {
		if v, ok := m[k]; ok && len(v) > 0 && string(v) != "null" {
			var s string
			if json.Unmarshal(v, &s) == nil {
				return s
			}
		}
	}
	return ""
}

func extractInt64(m map[string]json.RawMessage, keys ...string) int64 {
	for _, k := range keys {
		if v, ok := m[k]; ok && len(v) > 0 && string(v) != "null" {
			var n int64
			if json.Unmarshal(v, &n) == nil {
				return n
			}
			var f float64
			if json.Unmarshal(v, &f) == nil {
				return int64(math.Round(f))
			}
			var s string
			if json.Unmarshal(v, &s) == nil {
				if parsed, err := strconv.ParseInt(strings.TrimSpace(s), 10, 64); err == nil {
					return parsed
				}
			}
		}
	}
	return 0
}

func defaultString(s, fallback string) string {
	if strings.TrimSpace(s) == "" {
		return fallback
	}
	return s
}

func summarizeRawJSON(raw json.RawMessage, maxLen int) string {
	s := strings.TrimSpace(string(raw))
	if len(s) <= maxLen {
		return s
	}
	return s[:maxLen] + "..."
}
