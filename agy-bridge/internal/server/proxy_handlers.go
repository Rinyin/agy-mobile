package server

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"strings"
	"time"

	"agy-bridge/internal/config"
	"agy-bridge/internal/sysproxy"
)

func (s *Server) effectiveChildEnv() []string {
	s.cfgMu.RLock()
	extra := make([]string, len(s.cfg.Agy.ExtraEnv))
	copy(extra, s.cfg.Agy.ExtraEnv)
	s.cfgMu.RUnlock()

	if s.proxyMgr == nil {
		if len(extra) == 0 {
			return nil
		}
		return append(os.Environ(), extra...)
	}
	return s.proxyMgr.ChildEnv(os.Environ(), extra)
}

func (s *Server) activeTurnCount() int {
	s.turnsMu.Lock()
	n := len(s.activeTurns)
	s.turnsMu.Unlock()
	return n
}

// lockTurnsForStart acquires s.turnsMu only while no idle proxy reload is tearing down ACP pools,
// eliminating the active-turn start TOCTOU race against applyProxyReload.
func (s *Server) lockTurnsForStart() {
	for {
		s.turnsMu.Lock()
		if !s.proxyReloading {
			return
		}
		waitCh := s.proxyReloadDone
		s.turnsMu.Unlock()
		if waitCh != nil {
			<-waitCh
		}
	}
}

func (s *Server) isProxyReloadPending() bool {
	s.proxyMu.Lock()
	pending := s.proxyReloadPending
	s.proxyMu.Unlock()
	return pending
}

func (s *Server) currentProxyStatus() sysproxy.Status {
	s.proxyMu.Lock()
	pending := s.proxyReloadPending
	lastReloaded := s.proxyLastReloadedAt
	s.proxyMu.Unlock()

	active := s.activeTurnCount()
	if s.proxyMgr == nil {
		return sysproxy.Status{
			Mode:          config.DefaultProxyMode(),
			Source:        "none",
			ReloadPending: pending,
			ActiveTurns:   active,
		}
	}
	return s.proxyMgr.Status(pending, active, lastReloaded)
}

// StartProxyWatcher starts watching OS system proxy changes in the background
// until the server shuts down.
func (s *Server) StartProxyWatcher(interval time.Duration) {
	if s.proxyMgr == nil {
		return
	}
	go s.proxyMgr.Watch(s.rootCtx, interval, func(eff sysproxy.EffectiveProxy) {
		if s.shuttingDown.Load() {
			return
		}
		s.logger.Info("system proxy changed",
			"source", eff.Source,
			"enabled", eff.Enabled,
			"effective_url", sysproxy.RedactProxyURL(eff.PrimaryURL()),
		)
		s.applyProxyReload(false)
	})
}

// applyProxyReload serializes updates to child process proxy env across ACP, quota, and ecosystem services.
// If turns are active and force == false, marks reload_pending=true and defers ACP pool restart
// until active turns drop to 0; otherwise gates new turn starts atomically under turnsMu while
// gracefully closing/restarting idle ACP pools immediately.
func (s *Server) applyProxyReload(force bool) (reloaded bool, pending bool) {
	s.proxyMu.Lock()
	s.proxyDesiredSeq++
	targetSeq := s.proxyDesiredSeq
	s.proxyMu.Unlock()

	s.proxyReloadMu.Lock()
	defer s.proxyReloadMu.Unlock()

	for {
		s.proxyMu.Lock()
		if s.proxyDesiredSeq > targetSeq {
			targetSeq = s.proxyDesiredSeq
		}
		s.proxyMu.Unlock()

		env := s.effectiveChildEnv()
		if s.acpMgr != nil {
			s.acpMgr.SetProxyEnv(env)
		}
		if s.quota != nil {
			s.quota.SetProxyEnv(env)
			s.quota.InvalidateCache()
		}

		// Lock ordering: proxyReloadMu -> turnsMu -> proxyMu.
		s.turnsMu.Lock()
		active := len(s.activeTurns)
		if active > 0 && !force {
			s.proxyMu.Lock()
			s.proxyReloadPending = true
			s.proxyMu.Unlock()
			s.turnsMu.Unlock()

			s.emitEvent("", "proxy.updated", s.currentProxyStatus())
			return false, true
		}
		doneCh := make(chan struct{})
		s.proxyReloading = true
		s.proxyReloadDone = doneCh
		s.turnsMu.Unlock()

		var reloadEpoch uint64
		func() {
			defer func() {
				s.turnsMu.Lock()
				s.proxyReloading = false
				s.proxyReloadDone = nil
				close(doneCh)
				s.turnsMu.Unlock()
			}()
			if force && active > 0 {
				s.cancelAllActiveTurns()
			}
			if s.acpMgr != nil {
				if s.warmPool != nil {
					relCtx, relCancel := context.WithTimeout(context.Background(), warmBatchCloseTimeout)
					reloadEpoch = s.warmPool.BeginReload(relCtx)
					relCancel()
				}
				if err := s.acpMgr.ReloadWithProxy(env); err != nil {
					s.logger.Warn("acp pool reload with updated proxy returned error", "err", sysproxy.RedactText(err.Error()))
				}
			}
		}()

		if s.acpMgr != nil && !s.shuttingDown.Load() {
			go func(ep uint64) {
				ctx, cancel := context.WithTimeout(s.rootCtx, warmStartPoolTimeout)
				defer cancel()
				_, err := s.acpMgr.Start(ctx)
				if err != nil {
					s.logger.Warn("background acp restart after proxy reload failed (will retry on demand)", "err", sysproxy.RedactText(err.Error()))
				}
				if s.warmPool != nil {
					s.warmPool.FinishReload(ep, err)
				}
			}(reloadEpoch)
		}

		s.proxyMu.Lock()
		if targetSeq > s.proxyAppliedSeq {
			s.proxyAppliedSeq = targetSeq
		}
		hasNewer := s.proxyAppliedSeq < s.proxyDesiredSeq
		s.proxyReloadPending = hasNewer
		s.proxyLastReloadedAt = time.Now().UTC()
		if hasNewer {
			targetSeq = s.proxyDesiredSeq
		}
		s.proxyMu.Unlock()

		if !hasNewer {
			s.emitEvent("", "proxy.updated", s.currentProxyStatus())
			return true, false
		}
	}
}

func (s *Server) resolveBackingSessionID(ctx context.Context, logicalID string) string {
	logicalID = strings.TrimSpace(logicalID)
	if logicalID == "" {
		return ""
	}
	if s.store != nil {
		if sess, err := s.store.GetSession(ctx, logicalID); err == nil && sess != nil {
			if backing := effectiveACPSessionID(sess); backing != "" {
				return backing
			}
		}
	}
	s.acpAliasMu.RLock()
	for acpID, mappedLogical := range s.acpToLogical {
		if mappedLogical == logicalID && strings.TrimSpace(acpID) != "" {
			s.acpAliasMu.RUnlock()
			return strings.TrimSpace(acpID)
		}
	}
	s.acpAliasMu.RUnlock()
	return logicalID
}

func (s *Server) cancelAllActiveTurns() {
	s.turnsMu.Lock()
	sessionIDs := make([]string, 0, len(s.activeTurns))
	cancels := make([]context.CancelFunc, 0, len(s.activeTurns))
	for sid, st := range s.activeTurns {
		sessionIDs = append(sessionIDs, sid)
		st.skipAutoDequeue = true
		for _, c := range st.cancels {
			cancels = append(cancels, c)
		}
	}
	s.turnsMu.Unlock()

	for _, sid := range sessionIDs {
		s.permQueue.CancelSession(sid)
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		backingID := s.resolveBackingSessionID(ctx, sid)
		_ = s.acpMgr.Cancel(ctx, backingID)
		cancel()
	}
	for _, c := range cancels {
		c()
	}
}

func (s *Server) handleGetSystemProxy(w http.ResponseWriter, r *http.Request) {
	refreshParam := strings.TrimSpace(r.URL.Query().Get("refresh"))
	if s.proxyMgr != nil && (refreshParam == "1" || strings.EqualFold(refreshParam, "true")) {
		_, changed := s.proxyMgr.Refresh()
		if changed {
			s.applyProxyReload(false)
		}
	}
	writeJSON(w, http.StatusOK, s.currentProxyStatus())
}

func (s *Server) handlePutSystemProxy(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Mode          string `json:"mode"`
		ManualURL     string `json:"manual_url"`
		ManualNoProxy string `json:"manual_no_proxy"`
		ApplyNow      *bool  `json:"apply_now"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
		return
	}

	s.cfgMu.RLock()
	storedManualURL := s.cfg.Proxy.ManualURL
	s.cfgMu.RUnlock()

	submittedManualURL := req.ManualURL
	if sysproxy.ShouldPreserveManualURL(submittedManualURL, storedManualURL) {
		submittedManualURL = storedManualURL
	}

	newProxyCfg := sysproxy.Config{
		Mode:          req.Mode,
		ManualURL:     submittedManualURL,
		ManualNoProxy: req.ManualNoProxy,
	}
	normCfg, err := sysproxy.ValidateAndNormalizeConfig(newProxyCfg)
	if err != nil {
		writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
		return
	}

	// Persist config first (rolling back on disk error).
	s.cfgMu.Lock()
	prevCfg := s.cfg.Proxy
	s.cfg.Proxy = config.ProxyConfig{
		Mode:          normCfg.Mode,
		ManualURL:     normCfg.ManualURL,
		ManualNoProxy: normCfg.ManualNoProxy,
	}
	if err := s.saveConfigLocked(); err != nil {
		s.cfg.Proxy = prevCfg
		s.cfgMu.Unlock()
		writeError(w, http.StatusInternalServerError, CodeInternalError, "persist proxy config: "+err.Error())
		return
	}
	s.cfgMu.Unlock()

	var changed bool
	if s.proxyMgr != nil {
		_, changed, err = s.proxyMgr.UpdateConfig(normCfg)
		if err != nil {
			writeError(w, http.StatusBadRequest, CodeBadRequest, err.Error())
			return
		}
	}

	applyNow := true
	if req.ApplyNow != nil {
		applyNow = *req.ApplyNow
	}

	if applyNow {
		s.applyProxyReload(false)
	} else if changed {
		env := s.effectiveChildEnv()
		if s.acpMgr != nil {
			s.acpMgr.SetProxyEnv(env)
		}
		if s.quota != nil {
			s.quota.SetProxyEnv(env)
			s.quota.InvalidateCache()
		}
		s.proxyMu.Lock()
		s.proxyDesiredSeq++
		s.proxyReloadPending = true
		s.proxyMu.Unlock()
		s.emitEvent("", "proxy.updated", s.currentProxyStatus())
	}

	writeJSON(w, http.StatusOK, s.currentProxyStatus())
}

func (s *Server) handleReloadSystemProxy(w http.ResponseWriter, r *http.Request) {
	var req struct {
		Force bool `json:"force"`
	}
	if r.Body != nil {
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<20)).Decode(&req); err != nil && !errors.Is(err, io.EOF) {
			writeError(w, http.StatusBadRequest, CodeBadRequest, "invalid JSON request body")
			return
		}
	}

	if s.proxyMgr != nil {
		s.proxyMgr.Refresh()
	}
	s.applyProxyReload(req.Force)

	writeJSON(w, http.StatusOK, s.currentProxyStatus())
}
