package agentviz

import (
	"encoding/json"
	"strings"
)

const (
	// MaxBoardMessages caps the retained Swarm board messages in SwarmState (keeping the newest by seq).
	MaxBoardMessages = 200
	// MaxSwarmMembers caps the retained Swarm roster members in SwarmState.
	MaxSwarmMembers = 200
	// MaxSubagents caps the retained subagent records in AgentActivity.
	MaxSubagents = 200
	// MaxTrackedBriefs caps the retained in-memory member briefs in Tracker.
	MaxTrackedBriefs = 200
	// MaxBriefBytes caps the retained UTF-8 byte length of each member brief.
	MaxBriefBytes = 8192
)

// AgentActivity captures live subagent and swarm activity reconstructed purely
// from official ACP session/update tool_call and tool_call_update events.
type AgentActivity struct {
	Subagents []SubagentInfo `json:"subagents"`
	Swarm     *SwarmState    `json:"swarm,omitempty"`
	UpdatedAt string         `json:"updated_at,omitempty"`
}

// SubagentInfo represents a single subagent lifecycle tracked from invoke_subagent,
// manage_subagents, and send_message tool events.
type SubagentInfo struct {
	ID         string `json:"id"`
	ToolCallID string `json:"tool_call_id"`
	Role       string `json:"role"`
	TypeName   string `json:"type_name"`
	Model      string `json:"model"`
	Status     string `json:"status"` // "running" | "completed" | "failed" | "killed"
	Prompt     string `json:"prompt"`
	LastUpdate string `json:"last_update"`
	StartedAt  string `json:"started_at"`
	UpdatedAt  string `json:"updated_at"`
}

// SwarmState represents the active or historical swarm roster, plan threads, and message board.
type SwarmState struct {
	Active    bool                `json:"active"`
	Title     string              `json:"title"`
	GoalTitle string              `json:"goal_title"`
	GoalLine  string              `json:"goal_line"`
	Members   []SwarmMember       `json:"members"`
	Threads   []SwarmThread       `json:"threads"`
	Messages  []SwarmBoardMessage `json:"messages"`
	BoardHead int                 `json:"board_head"`
	UpdatedAt string              `json:"updated_at"`
}

// SwarmMember describes one swarm member in the roster.
type SwarmMember struct {
	Name           string `json:"name"`
	Role           string `json:"role"`
	Model          string `json:"model"`
	State          string `json:"state"` // "working" | "waiting" | "stopped" | "killed"
	Task           string `json:"task"`
	LastPostSeq    int    `json:"last_post_seq"`
	LastPostTime   string `json:"last_post_time"`
	ConversationID string `json:"conversation_id"`
	Workspace      string `json:"workspace,omitempty"`
}

// SwarmThread describes a logical work thread extracted from swarm/plan.json tool inputs.
type SwarmThread struct {
	ID    string   `json:"id"`
	Title string   `json:"title"`
	Goal  string   `json:"goal"`
	Tasks []string `json:"tasks"`
}

// SwarmBoardMessage represents a single message on the shared swarm message board.
type SwarmBoardMessage struct {
	Seq   int    `json:"seq"`
	Agent string `json:"agent"`
	Text  string `json:"text"`
	Time  string `json:"time"`
	Kind  string `json:"kind"` // "post" | "brief"
}

// ToolEvent is the normalized ACP tool_call / tool_call_update input fed to ApplyToolEvent.
type ToolEvent struct {
	ParentSessionID string          `json:"parent_session_id,omitempty"`
	ToolCallID      string          `json:"tool_call_id"`
	ToolName        string          `json:"tool_name"`
	Title           string          `json:"title"`
	Status          string          `json:"status"`
	RawInput        json.RawMessage `json:"raw_input,omitempty"`
	RawOutput       json.RawMessage `json:"raw_output,omitempty"`
	ContentText     string          `json:"content_text,omitempty"`
	Meta            json.RawMessage `json:"meta,omitempty"`
	Locations       []string        `json:"locations,omitempty"`
}

// SessionRef is a lightweight official ACP session/list entry used for ToS-compliant
// Swarm worker conversation_id correlation without ever touching ~/.gemini/.
type SessionRef struct {
	SessionID string
	Cwd       string
	Title     string
	UpdatedAt string
}

// ActivitySummary provides lightweight session-list counters derived from AgentActivity.
type ActivitySummary struct {
	SubagentCount        int  `json:"subagent_count"`
	RunningSubagentCount int  `json:"running_subagent_count"`
	HasSwarm             bool `json:"has_swarm"`
	SwarmWorkingCount    int  `json:"swarm_working_count"`
	SwarmMemberCount     int  `json:"swarm_member_count"`
	SwarmBoardHead       int  `json:"swarm_board_head"`
}

// NewActivity returns an initialized empty AgentActivity with non-nil slices.
func NewActivity() *AgentActivity {
	return &AgentActivity{
		Subagents: []SubagentInfo{},
	}
}

// HasActivity reports whether act contains any tracked subagents or swarm state.
func HasActivity(act *AgentActivity) bool {
	if act == nil {
		return false
	}
	return len(act.Subagents) > 0 || act.Swarm != nil
}

// Normalize ensures non-nil slices on act so JSON serialization always produces [] rather than null.
func Normalize(act *AgentActivity) *AgentActivity {
	if act == nil {
		return NewActivity()
	}
	if act.Subagents == nil {
		act.Subagents = []SubagentInfo{}
	}
	if act.Swarm != nil {
		if act.Swarm.Members == nil {
			act.Swarm.Members = []SwarmMember{}
		}
		if act.Swarm.Threads == nil {
			act.Swarm.Threads = []SwarmThread{}
		}
		for i := range act.Swarm.Threads {
			if act.Swarm.Threads[i].Tasks == nil {
				act.Swarm.Threads[i].Tasks = []string{}
			}
		}
		if act.Swarm.Messages == nil {
			act.Swarm.Messages = []SwarmBoardMessage{}
		}
	}
	return act
}

// Clone returns a deep copy of act safe for concurrent read/serialization.
func Clone(act *AgentActivity) *AgentActivity {
	if act == nil {
		return NewActivity()
	}
	cp := &AgentActivity{
		Subagents: make([]SubagentInfo, len(act.Subagents)),
		UpdatedAt: act.UpdatedAt,
	}
	copy(cp.Subagents, act.Subagents)
	if act.Swarm != nil {
		sw := &SwarmState{
			Active:    act.Swarm.Active,
			Title:     act.Swarm.Title,
			GoalTitle: act.Swarm.GoalTitle,
			GoalLine:  act.Swarm.GoalLine,
			Members:   make([]SwarmMember, len(act.Swarm.Members)),
			Threads:   make([]SwarmThread, len(act.Swarm.Threads)),
			Messages:  make([]SwarmBoardMessage, len(act.Swarm.Messages)),
			BoardHead: act.Swarm.BoardHead,
			UpdatedAt: act.Swarm.UpdatedAt,
		}
		copy(sw.Members, act.Swarm.Members)
		for i, th := range act.Swarm.Threads {
			tasks := make([]string, len(th.Tasks))
			copy(tasks, th.Tasks)
			sw.Threads[i] = SwarmThread{
				ID:    th.ID,
				Title: th.Title,
				Goal:  th.Goal,
				Tasks: tasks,
			}
		}
		copy(sw.Messages, act.Swarm.Messages)
		cp.Swarm = sw
	}
	return cp
}

// UnmarshalActivity decodes persisted agent_activity_json, returning a normalized empty
// AgentActivity when raw is empty or unparseable.
func UnmarshalActivity(raw string) *AgentActivity {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return NewActivity()
	}
	var act AgentActivity
	if err := json.Unmarshal([]byte(trimmed), &act); err != nil {
		return NewActivity()
	}
	return Normalize(&act)
}

// MarshalActivity encodes act into compact JSON with normalized non-nil slices.
func MarshalActivity(act *AgentActivity) (string, error) {
	b, err := json.Marshal(Normalize(Clone(act)))
	if err != nil {
		return "", err
	}
	return string(b), nil
}

// Summary computes lightweight counters for SessionSummary and UI badges.
func Summary(act *AgentActivity) ActivitySummary {
	if act == nil {
		return ActivitySummary{}
	}
	s := ActivitySummary{
		SubagentCount: len(act.Subagents),
	}
	for _, sub := range act.Subagents {
		if strings.EqualFold(sub.Status, "running") {
			s.RunningSubagentCount++
		}
	}
	if act.Swarm != nil {
		s.HasSwarm = true
		s.SwarmBoardHead = act.Swarm.BoardHead
		for _, m := range act.Swarm.Members {
			if !strings.EqualFold(m.State, "killed") {
				s.SwarmMemberCount++
			}
			if strings.EqualFold(m.State, "working") {
				s.SwarmWorkingCount++
			}
		}
	}
	return s
}
