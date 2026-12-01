package server

import (
	"encoding/json"
	"errors"
	"net/http"
	"strings"

	"agy-bridge/internal/ecosystem"
)

func (s *Server) handleListMCP(w http.ResponseWriter, r *http.Request) {
	res := s.ecosystem.ListMCP(r.Context())
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleAddMCP(w http.ResponseWriter, r *http.Request) {
	var req ecosystem.AddMCPRequest
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	out, err := s.ecosystem.AddMCP(r.Context(), req)
	if err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"added":  true,
		"name":   strings.TrimSpace(req.Name),
		"output": out,
	})
}

func (s *Server) handleEnableMCP(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if err := s.ecosystem.EnableMCP(r.Context(), name); err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name":    strings.TrimSpace(name),
		"enabled": true,
	})
}

func (s *Server) handleDisableMCP(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if err := s.ecosystem.DisableMCP(r.Context(), name); err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name":    strings.TrimSpace(name),
		"enabled": false,
	})
}

func (s *Server) handleRemoveMCP(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if err := s.ecosystem.RemoveMCP(r.Context(), name); err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name":    strings.TrimSpace(name),
		"deleted": true,
	})
}

func (s *Server) handleListPlugins(w http.ResponseWriter, r *http.Request) {
	res := s.ecosystem.ListPlugins(r.Context())
	writeJSON(w, http.StatusOK, res)
}

func (s *Server) handleInstallPlugin(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Target string `json:"target"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}
	out, err := s.ecosystem.InstallPlugin(r.Context(), req.Target)
	if err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusCreated, map[string]any{
		"installed": true,
		"target":    strings.TrimSpace(req.Target),
		"output":    out,
	})
}

func (s *Server) handleEnablePlugin(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if err := s.ecosystem.EnablePlugin(r.Context(), name); err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name":    strings.TrimSpace(name),
		"enabled": true,
	})
}

func (s *Server) handleDisablePlugin(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if err := s.ecosystem.DisablePlugin(r.Context(), name); err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name":    strings.TrimSpace(name),
		"enabled": false,
	})
}

func (s *Server) handleUninstallPlugin(w http.ResponseWriter, r *http.Request) {
	name := r.PathValue("name")
	if err := s.ecosystem.UninstallPlugin(r.Context(), name); err != nil {
		if errors.Is(err, ecosystem.ErrInvalidInput) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"name":        strings.TrimSpace(name),
		"uninstalled": true,
		"deleted":     true,
	})
}

func (s *Server) handleListAgents(w http.ResponseWriter, r *http.Request) {
	res := s.ecosystem.ListAgents(r.Context())
	writeJSON(w, http.StatusOK, res)
}
