package server

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/http"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"

	"agy-bridge/internal/acp"
)

const (
	quotaCacheTTL       = 60 * time.Second
	quotaCmdTimeout     = 15 * time.Second
	quotaPrintTimeout   = "12s"
	quotaMaxOutputBytes = 1 << 20 // 1 MiB cap per subprocess stream
)

// QuotaSnapshot is the normalized REST response for GET /api/v1/quota.
type QuotaSnapshot struct {
	Available         bool           `json:"available"`
	UnavailableReason string         `json:"unavailable_reason"`
	Tier              *acp.QuotaTier `json:"tier,omitempty"`
	Description       string         `json:"description"`
	Groups            []QuotaGroup   `json:"groups"`
	Credits           QuotaCredits   `json:"credits"`
	FetchedAt         string         `json:"fetched_at"`
}

// QuotaGroup describes one shared-limit model family (e.g., Gemini Models, Claude and GPT models).
type QuotaGroup struct {
	Name        string        `json:"name"`
	Description string        `json:"description"`
	Buckets     []QuotaBucket `json:"buckets"`
}

// QuotaBucket represents a single quota window (e.g., weekly, 5h) inside a QuotaGroup.
type QuotaBucket struct {
	ID                string  `json:"id"`
	Name              string  `json:"name"`
	Description       string  `json:"description"`
	Window            string  `json:"window"`
	RemainingFraction float64 `json:"remaining_fraction"`
	RemainingPercent  float64 `json:"remaining_percent"`
	ResetTime         string  `json:"reset_time"`
}

// QuotaCredits reports AI credits balance from `agy -p "/credits" --output-format json`.
type QuotaCredits struct {
	Available        bool    `json:"available"`
	RemainingCredits float64 `json:"remaining_credits"`
}

type quotaFlight struct {
	done chan struct{}
	snap *QuotaSnapshot
	err  error
}

type quotaService struct {
	binPath    string
	extraEnv   []string
	tierFn     func() *acp.QuotaTier
	baseCtx    context.Context
	ttl        time.Duration
	cmdTimeout time.Duration
	nowFn      func() time.Time
	cmdBuilder func(ctx context.Context, name string, args ...string) *exec.Cmd

	envMu    sync.RWMutex
	proxyEnv []string

	mu       sync.Mutex
	cached   *QuotaSnapshot
	cachedAt time.Time
	inFlight *quotaFlight
}

func newQuotaService(binPath string, extraEnv []string, tierFn func() *acp.QuotaTier, baseCtx context.Context) *quotaService {
	if strings.TrimSpace(binPath) == "" {
		binPath = "agy"
	}
	if baseCtx == nil {
		baseCtx = context.Background()
	}
	envCopy := make([]string, len(extraEnv))
	copy(envCopy, extraEnv)
	return &quotaService{
		binPath:    binPath,
		extraEnv:   envCopy,
		tierFn:     tierFn,
		baseCtx:    baseCtx,
		ttl:        quotaCacheTTL,
		cmdTimeout: quotaCmdTimeout,
		nowFn:      func() time.Time { return time.Now().UTC() },
	}
}

// SetProxyEnv updates the resolved environment injected into `agy -p /usage` and `/credits`.
func (q *quotaService) SetProxyEnv(env []string) {
	q.envMu.Lock()
	if env == nil {
		q.proxyEnv = nil
	} else {
		cp := make([]string, len(env))
		copy(cp, env)
		q.proxyEnv = cp
	}
	q.envMu.Unlock()
}

// InvalidateCache clears any cached quota snapshot so the next request fetches fresh data.
func (q *quotaService) InvalidateCache() {
	q.mu.Lock()
	q.cached = nil
	q.cachedAt = time.Time{}
	q.mu.Unlock()
}

// Fetch returns a cached QuotaSnapshot (within TTL) or runs a single-flight concurrent
// fetch against official unmodified `agy -p "/usage"` and `agy -p "/credits"`.
func (q *quotaService) Fetch(ctx context.Context, forceRefresh bool) (*QuotaSnapshot, error) {
	q.mu.Lock()
	if !forceRefresh && q.cached != nil && q.nowFn().Sub(q.cachedAt) < q.ttl {
		snap := cloneQuotaSnapshot(q.cached)
		q.mu.Unlock()
		q.attachTier(snap)
		return snap, nil
	}

	fl := q.inFlight
	if fl == nil {
		fl = &quotaFlight{done: make(chan struct{})}
		q.inFlight = fl
		q.mu.Unlock()

		go func() {
			runCtx, cancel := context.WithTimeout(q.baseCtx, q.cmdTimeout)
			defer cancel()

			snap, err := q.fetchLive(runCtx)

			q.mu.Lock()
			if err == nil && snap != nil {
				q.cached = cloneQuotaSnapshot(snap)
				q.cachedAt = q.nowFn()
			}
			fl.snap = snap
			fl.err = err
			if q.inFlight == fl {
				q.inFlight = nil
			}
			close(fl.done)
			q.mu.Unlock()
		}()
	} else {
		q.mu.Unlock()
	}

	select {
	case <-fl.done:
		if fl.err != nil {
			return nil, fl.err
		}
		snap := cloneQuotaSnapshot(fl.snap)
		q.attachTier(snap)
		return snap, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (q *quotaService) attachTier(snap *QuotaSnapshot) {
	if snap == nil || q.tierFn == nil {
		return
	}
	if tier := q.tierFn(); tier != nil {
		cp := *tier
		snap.Tier = &cp
	}
}

func (q *quotaService) fetchLive(ctx context.Context) (*QuotaSnapshot, error) {
	type cmdOutcome struct {
		stdout   []byte
		stderr   []byte
		exitCode int
		err      error
	}

	var (
		usageRes   cmdOutcome
		creditsRes cmdOutcome
		wg         sync.WaitGroup
	)
	wg.Add(2)
	go func() {
		defer wg.Done()
		usageRes.stdout, usageRes.stderr, usageRes.exitCode, usageRes.err = q.runAgyPrintCommand(ctx, "/usage")
	}()
	go func() {
		defer wg.Done()
		creditsRes.stdout, creditsRes.stderr, creditsRes.exitCode, creditsRes.err = q.runAgyPrintCommand(ctx, "/credits")
	}()
	wg.Wait()

	fetchedAt := q.nowFn().UTC().Format(time.RFC3339)
	var tier *acp.QuotaTier
	if q.tierFn != nil {
		if t := q.tierFn(); t != nil {
			cp := *t
			tier = &cp
		}
	}

	// Handle documented exit code 2 (e.g. GEMINI_API_KEY mode where no Google account quota exists)
	// gracefully as HTTP 200 with available=false.
	if usageRes.exitCode == 2 {
		reason := extractUnavailableReason(usageRes.stdout, usageRes.stderr)
		if reason == "" {
			reason = "Account quota is unavailable for the current authentication method."
		}
		return &QuotaSnapshot{
			Available:         false,
			UnavailableReason: reason,
			Tier:              tier,
			Groups:            []QuotaGroup{},
			Credits:           QuotaCredits{},
			FetchedAt:         fetchedAt,
		}, nil
	}

	if usageRes.err != nil {
		detail := extractUnavailableReason(usageRes.stdout, usageRes.stderr)
		if detail != "" {
			return nil, fmt.Errorf("agy /usage failed (exit %d): %s", usageRes.exitCode, detail)
		}
		return nil, fmt.Errorf("agy /usage failed: %w", usageRes.err)
	}

	usageEnv, err := decodeAgyPrintEnvelope(usageRes.stdout)
	if err != nil {
		return nil, fmt.Errorf("decode agy /usage output: %w", err)
	}

	if usageEnv.Status != "" && !strings.EqualFold(usageEnv.Status, "SUCCESS") {
		reason := firstNonEmptyString(usageEnv.Error, usageEnv.Response, "Account quota is currently unavailable.")
		return &QuotaSnapshot{
			Available:         false,
			UnavailableReason: truncateQuotaText(reason, 400),
			Tier:              tier,
			Groups:            []QuotaGroup{},
			Credits:           parseCreditsOutcome(creditsRes.stdout, creditsRes.exitCode, creditsRes.err),
			FetchedAt:         fetchedAt,
		}, nil
	}

	var usageData rawUsageData
	if len(usageEnv.Command.Data) > 0 {
		if err := json.Unmarshal(usageEnv.Command.Data, &usageData); err != nil {
			return nil, fmt.Errorf("decode agy /usage command.data: %w", err)
		}
	}

	groups := make([]QuotaGroup, 0, len(usageData.Groups))
	for _, g := range usageData.Groups {
		buckets := make([]QuotaBucket, 0, len(g.Buckets))
		for _, b := range g.Buckets {
			frac := clampFraction(b.RemainingFraction)
			pct := math.Round(frac*1000) / 10
			buckets = append(buckets, QuotaBucket{
				ID:                strings.TrimSpace(b.ID),
				Name:              strings.TrimSpace(b.Name),
				Description:       strings.TrimSpace(b.Description),
				Window:            strings.TrimSpace(b.Window),
				RemainingFraction: frac,
				RemainingPercent:  pct,
				ResetTime:         normalizeQuotaResetTime(b.ResetTime),
			})
		}
		groups = append(groups, QuotaGroup{
			Name:        strings.TrimSpace(g.Name),
			Description: strings.TrimSpace(g.Description),
			Buckets:     buckets,
		})
	}

	credits := parseCreditsOutcome(creditsRes.stdout, creditsRes.exitCode, creditsRes.err)

	return &QuotaSnapshot{
		Available:   true,
		Tier:        tier,
		Description: strings.TrimSpace(usageData.Description),
		Groups:      groups,
		Credits:     credits,
		FetchedAt:   fetchedAt,
	}, nil
}

func (q *quotaService) runAgyPrintCommand(ctx context.Context, slashCmd string) (stdout, stderr []byte, exitCode int, err error) {
	builder := q.cmdBuilder
	if builder == nil {
		builder = exec.CommandContext
	}
	cmd := builder(
		ctx,
		q.binPath,
		"-p", slashCmd,
		"--output-format", "json",
		"--print-timeout", quotaPrintTimeout,
	)
	// Explicit nil Stdin attaches /dev/null in Go's os/exec (guaranteed non-interactive).
	cmd.Stdin = nil
	q.envMu.RLock()
	pEnv := q.proxyEnv
	q.envMu.RUnlock()
	if pEnv != nil {
		envCopy := make([]string, len(pEnv))
		copy(envCopy, pEnv)
		cmd.Env = envCopy
	} else if len(q.extraEnv) > 0 {
		cmd.Env = append(os.Environ(), q.extraEnv...)
	}

	var outBuf, errBuf limitedBuffer
	outBuf.limit = quotaMaxOutputBytes
	errBuf.limit = quotaMaxOutputBytes
	cmd.Stdout = &outBuf
	cmd.Stderr = &errBuf

	runErr := cmd.Run()
	if runErr != nil {
		var exitErr *exec.ExitError
		if errors.As(runErr, &exitErr) {
			return outBuf.Bytes(), errBuf.Bytes(), exitErr.ExitCode(), runErr
		}
		return outBuf.Bytes(), errBuf.Bytes(), -1, runErr
	}
	return outBuf.Bytes(), errBuf.Bytes(), 0, nil
}

func (s *Server) handleGetQuota(w http.ResponseWriter, r *http.Request) {
	refreshRaw := strings.TrimSpace(r.URL.Query().Get("refresh"))
	forceRefresh := strings.EqualFold(refreshRaw, "true") || refreshRaw == "1"

	snap, err := s.quota.Fetch(r.Context(), forceRefresh)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return
		}
		writeError(w, http.StatusBadGateway, CodeInternalError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, snap)
}

// --- Raw JSON decoding & normalization helpers ---

type agyPrintEnvelope struct {
	Status   string `json:"status"`
	Response string `json:"response"`
	Error    string `json:"error"`
	Command  struct {
		Name string          `json:"name"`
		Data json.RawMessage `json:"data"`
	} `json:"command"`
}

type rawUsageData struct {
	Description string          `json:"description"`
	Groups      []rawUsageGroup `json:"groups"`
}

type rawUsageGroup struct {
	Name        string           `json:"name"`
	Description string           `json:"description"`
	Buckets     []rawUsageBucket `json:"buckets"`
}

type rawUsageBucket struct {
	ID                string  `json:"id"`
	Name              string  `json:"name"`
	Description       string  `json:"description"`
	Window            string  `json:"window"`
	RemainingFraction float64 `json:"remaining_fraction"`
	ResetTime         string  `json:"reset_time"`
}

type rawCreditsData struct {
	RemainingCredits *float64 `json:"remaining_credits"`
}

func decodeAgyPrintEnvelope(raw []byte) (*agyPrintEnvelope, error) {
	trimmed := bytes.TrimSpace(raw)
	if len(trimmed) == 0 {
		return nil, errors.New("empty stdout from agy")
	}
	var env agyPrintEnvelope
	if err := json.Unmarshal(trimmed, &env); err == nil {
		return &env, nil
	}

	// Resilient fallback: scan for an embedded JSON object if non-JSON preamble was printed.
	for start := 0; start < len(trimmed); {
		rel := bytes.IndexByte(trimmed[start:], '{')
		if rel < 0 {
			break
		}
		pos := start + rel
		dec := json.NewDecoder(bytes.NewReader(trimmed[pos:]))
		var candidate agyPrintEnvelope
		if err := dec.Decode(&candidate); err == nil {
			if candidate.Status != "" || candidate.Command.Name != "" || len(candidate.Command.Data) > 0 || candidate.Response != "" {
				return &candidate, nil
			}
		}
		start = pos + 1
	}
	return nil, errors.New("no valid JSON object found in agy output")
}

func parseCreditsOutcome(stdout []byte, exitCode int, runErr error) QuotaCredits {
	if runErr != nil || exitCode != 0 {
		return QuotaCredits{Available: false, RemainingCredits: 0}
	}
	env, err := decodeAgyPrintEnvelope(stdout)
	if err != nil {
		return QuotaCredits{Available: false, RemainingCredits: 0}
	}
	if env.Status != "" && !strings.EqualFold(env.Status, "SUCCESS") {
		return QuotaCredits{Available: false, RemainingCredits: 0}
	}
	if len(env.Command.Data) == 0 {
		return QuotaCredits{Available: false, RemainingCredits: 0}
	}
	var data rawCreditsData
	if err := json.Unmarshal(env.Command.Data, &data); err != nil || data.RemainingCredits == nil {
		return QuotaCredits{Available: false, RemainingCredits: 0}
	}
	val := *data.RemainingCredits
	if math.IsNaN(val) || math.IsInf(val, 0) || val < 0 {
		val = 0
	}
	return QuotaCredits{
		Available:        true,
		RemainingCredits: val,
	}
}

func extractUnavailableReason(stdout, stderr []byte) string {
	if env, err := decodeAgyPrintEnvelope(stdout); err == nil {
		if msg := firstNonEmptyString(env.Error, env.Response); msg != "" {
			return truncateQuotaText(msg, 400)
		}
	}
	if msg := strings.TrimSpace(string(stderr)); msg != "" {
		return truncateQuotaText(msg, 400)
	}
	if msg := strings.TrimSpace(string(stdout)); msg != "" {
		return truncateQuotaText(msg, 400)
	}
	return ""
}

func clampFraction(v float64) float64 {
	if math.IsNaN(v) || math.IsInf(v, 0) || v < 0 {
		return 0
	}
	if v > 1 {
		return 1
	}
	return v
}

// normalizeQuotaResetTime converts ISO-8601 timestamps to UTC RFC3339, mapping Unix epoch
// (<= 1970-01-01T00:00:00Z, emitted by agy for unused 100% 5h windows) to "".
func normalizeQuotaResetTime(raw string) string {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return ""
	}
	for _, layout := range []string{time.RFC3339Nano, time.RFC3339} {
		if t, err := time.Parse(layout, trimmed); err == nil {
			utc := t.UTC()
			if utc.Unix() <= 0 {
				return ""
			}
			return utc.Format(time.RFC3339)
		}
	}
	return ""
}

func cloneQuotaSnapshot(src *QuotaSnapshot) *QuotaSnapshot {
	if src == nil {
		return &QuotaSnapshot{Groups: []QuotaGroup{}}
	}
	cp := *src
	if src.Tier != nil {
		t := *src.Tier
		cp.Tier = &t
	}
	cp.Groups = make([]QuotaGroup, len(src.Groups))
	for i, g := range src.Groups {
		buckets := make([]QuotaBucket, len(g.Buckets))
		copy(buckets, g.Buckets)
		cp.Groups[i] = QuotaGroup{
			Name:        g.Name,
			Description: g.Description,
			Buckets:     buckets,
		}
	}
	return &cp
}

func truncateQuotaText(s string, maxRunes int) string {
	s = strings.TrimSpace(s)
	runes := []rune(s)
	if len(runes) <= maxRunes {
		return s
	}
	if maxRunes <= 3 {
		return string(runes[:maxRunes])
	}
	return string(runes[:maxRunes-3]) + "..."
}

type limitedBuffer struct {
	buf   bytes.Buffer
	limit int
}

func (b *limitedBuffer) Write(p []byte) (int, error) {
	if b.limit > 0 {
		rem := b.limit - b.buf.Len()
		if rem > 0 {
			if len(p) <= rem {
				_, _ = b.buf.Write(p)
			} else {
				_, _ = b.buf.Write(p[:rem])
			}
		}
	} else {
		_, _ = b.buf.Write(p)
	}
	// Always report full write so subprocess never blocks on SIGPIPE.
	return len(p), nil
}

func (b *limitedBuffer) Bytes() []byte {
	return b.buf.Bytes()
}
