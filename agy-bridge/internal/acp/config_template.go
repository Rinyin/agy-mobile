package acp

func NewSessionConfigTemplate(sm *SessionMeta) *SessionConfigTemplate {
	if sm == nil || (len(sm.ConfigOptions) == 0 && len(sm.Modes) == 0) {
		return nil
	}
	return (&SessionConfigTemplate{
		ConfigOptions: sm.ConfigOptions,
		Modes:         sm.Modes,
		CurrentModeID: sm.CurrentModeID,
	}).Clone()
}

func (t *SessionConfigTemplate) Clone() *SessionConfigTemplate {
	if t == nil {
		return nil
	}
	options := cloneConfigOptions(t.ConfigOptions)
	if options == nil {
		options = []ConfigOption{}
	}
	return &SessionConfigTemplate{
		ConfigOptions: options,
		Modes:         append([]ModeOption{}, t.Modes...),
		CurrentModeID: t.CurrentModeID,
	}
}
