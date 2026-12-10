package server

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"agy-bridge/internal/acp"
	"agy-bridge/internal/config"
	"agy-bridge/internal/store"
)

func hardeningRelease(ch chan struct{}) func() {
	var once sync.Once
	return func() { once.Do(func() { close(ch) }) }
}

func hardeningReceive[T any](t *testing.T, ch <-chan T) T {
	t.Helper()
	select {
	case value := <-ch:
		return value
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for hardening transition")
		var zero T
		return zero
	}
}

func hardeningPoolConfig(initial, overflow int) config.WarmPoolConfig {
	return config.WarmPoolConfig{InitialIdle: intPtr(initial), MinIdle: intPtr(0), MaxOverflow: intPtr(overflow)}
}

func TestHardeningCanonicalAliasAndHistory(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(3, 1), []string{"p1", "p2"}, fake, nil, false)
	alias := filepath.Join(t.TempDir(), "alias")
	if err := os.Symlink(dirs["p1"], alias); err != nil {
		t.Skipf("symlinks unavailable: %v", err)
	}
	srv.cfgMu.Lock()
	srv.cfg.Projects[0].Path = alias
	srv.cfgMu.Unlock()
	now := time.Now().UTC()
	insertHistSession(t, srv.store, "alias-a", "", alias, "", now)
	insertHistSession(t, srv.store, "alias-b", "", dirs["p1"], "", now.Add(-time.Minute))
	insertHistSession(t, srv.store, "p2-old", "p2", dirs["p2"], "", now.Add(-time.Hour))
	targets := srv.warmPool.planStartupTargets()
	if len(targets) != 3 || targets[0].projectID != "p1" {
		t.Fatalf("alias cwd was not included in history: %+v", targets)
	}
	canonical, err := config.ResolveSafeWorkspacePath(dirs["p1"])
	if err != nil {
		t.Fatal(err)
	}
	if !config.PathsEqual(targets[0].cwd, canonical) {
		t.Fatalf("startup cwd is not canonical: %q", targets[0].cwd)
	}
	if status := srv.warmPool.Hint(acp.PoolStandard, "p1", alias); status != "queued" {
		t.Fatal(status)
	}
	waitWarmCond(t, 3*time.Second, "alias warm ready", func() bool { return srv.warmPool.Snapshot().ReadyCount == 1 })
	meta, abort, hit := srv.warmPool.Claim(context.Background(), acp.PoolStandard, "p1", dirs["p1"])
	if !hit || meta == nil {
		t.Fatal("canonical path missed symlink warm slot")
	}
	abort()
}

func TestHardeningQueuedEvictionSharesClosingBudget(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(1, 0), []string{"p1", "p2"}, fake, nil, true)
	waitWarmCond(t, 3*time.Second, "initial ready", func() bool { return srv.warmPool.Snapshot().ReadyCount == 1 })
	srv.warmPool.mu.Lock()
	oldSID := srv.warmPool.slots[0].sessionID
	oldClient := srv.warmPool.slots[0].client
	oldGen := srv.warmPool.slots[0].poolGen
	srv.warmPool.mu.Unlock()
	gate := make(chan struct{})
	release := hardeningRelease(gate)
	defer release()
	fake.mu.Lock()
	fake.closeGate = gate
	fake.mu.Unlock()
	if status := srv.warmPool.Hint(acp.PoolStandard, "p2", dirs["p2"]); status != "queued" {
		t.Fatalf("first full eviction broke #6: %s", status)
	}
	waitWarmCond(t, 3*time.Second, "old close entered", func() bool { fake.mu.Lock(); defer fake.mu.Unlock(); return len(fake.closedReqs) == 1 })
	if len(fake.getNewReqs()) != 1 {
		t.Fatal("new upstream request bypassed closing reservation")
	}
	srv.warmPool.mu.Lock()
	resources := len(srv.warmPool.resources)
	srv.warmPool.mu.Unlock()
	if resources != 1 || srv.warmPool.Snapshot().WarmingCount != 1 {
		t.Fatalf("shared budget=%d snapshot=%+v", resources, srv.warmPool.Snapshot())
	}
	release()
	waitWarmCond(t, 3*time.Second, "replacement ready", func() bool { return srv.warmPool.Snapshot().ReadyCount == 1 })
	fake.mu.Lock()
	closed := fake.closedReqs[0]
	fake.mu.Unlock()
	if closed.SessionID != oldSID || closed.Client != oldClient || closed.Generation != oldGen {
		t.Fatalf("wrong close owner: %+v", closed)
	}
	retired, err := srv.store.ListRetiredACPSessions(context.Background())
	if err != nil || !slices.Contains(retired, oldSID) {
		t.Fatalf("missing durable retirement: %v %v", retired, err)
	}
	if err := srv.syncSessionsFromACP(context.Background(), true); err != nil {
		t.Fatal(err)
	}
	if _, err := srv.store.GetSession(context.Background(), oldSID); err == nil {
		t.Fatal("closed upstream history was imported")
	}
}

func TestHardeningLateCreationQuarantineAndOriginalClose(t *testing.T) {
	fake := newWarmFakeACP()
	gate := make(chan struct{})
	release := hardeningRelease(gate)
	defer release()
	started := make(chan string, 1)
	fake.onNewFn = func(pool, cwd, sid string, _ []string, _ func(string, any)) *acp.RPCError {
		if strings.HasSuffix(cwd, "proj-p1") {
			fake.mu.Lock()
			fake.listItems = append(fake.listItems, acp.SessionListItem{SessionID: sid, Cwd: cwd, Pool: pool, UpdatedAt: time.Now().UTC()})
			fake.mu.Unlock()
			started <- sid
			<-gate
		}
		return nil
	}
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 1), []string{"p1", "p2"}, fake, nil, false)
	if status := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"]); status != "queued" {
		t.Fatal(status)
	}
	sid := hardeningReceive(t, started)
	srv.warmPool.mu.Lock()
	client := srv.warmPool.slots[0].client
	gen := srv.warmPool.slots[0].poolGen
	srv.warmPool.mu.Unlock()
	ctx, cancel := context.WithCancel(context.Background())
	claimDone := make(chan bool, 1)
	go func() { _, _, hit := srv.warmPool.Claim(ctx, acp.PoolStandard, "p1", dirs["p1"]); claimDone <- hit }()
	waitWarmCond(t, 3*time.Second, "claim reserved", func() bool {
		srv.warmPool.mu.Lock()
		defer srv.warmPool.mu.Unlock()
		return srv.warmPool.slots[0].claimed
	})
	if status := srv.warmPool.Hint(acp.PoolStandard, "p2", dirs["p2"]); status != "queued" {
		t.Fatal(status)
	}
	cancel()
	if hardeningReceive(t, claimDone) {
		t.Fatal("canceled claimant obtained session")
	}
	waitWarmCond(t, 3*time.Second, "caller create count released", func() bool { count, _ := srv.sessionCreateSnapshot(); return count == 0 })
	if !srv.acpMgr.IsDiscoveryQuarantined(acp.PoolStandard) {
		t.Fatal("unresolved upstream request was not isolated")
	}
	now := time.Now().UTC()
	if err := srv.store.UpsertSession(context.Background(), store.Session{SessionID: "known", ProjectID: "p1", Cwd: dirs["p1"], Pool: acp.PoolStandard, Status: store.StatusIdle, CreatedAt: now, UpdatedAt: now}); err != nil {
		t.Fatal(err)
	}
	srv.markACPSessionCommitted("known")
	fake.mu.Lock()
	fake.listItems = append(fake.listItems, acp.SessionListItem{SessionID: "external", Cwd: dirs["p1"], Pool: acp.PoolStandard, UpdatedAt: now}, acp.SessionListItem{SessionID: "known", Cwd: dirs["p1"], Pool: acp.PoolStandard, Title: "updated", UpdatedAt: now})
	fake.mu.Unlock()
	if err := srv.syncSessionsFromACP(context.Background(), true); err != nil {
		t.Fatal(err)
	}
	for _, unknown := range []string{sid, "external"} {
		if _, err := srv.store.GetSession(context.Background(), unknown); err == nil {
			t.Fatalf("unresolved unknown imported: %s", unknown)
		}
	}
	known, err := srv.store.GetSession(context.Background(), "known")
	if err != nil || known.Title != "updated" {
		t.Fatalf("known sessions were starved: %+v %v", known, err)
	}
	release()
	waitWarmCond(t, 3*time.Second, "late session durably retired", func() bool {
		ids, err := srv.store.ListRetiredACPSessions(context.Background())
		return err == nil && slices.Contains(ids, sid) && slices.Contains(fake.getClosedIDs(), sid)
	})
	fake.mu.Lock()
	var closeReq *warmFakeCloseReq
	for i := range fake.closedReqs {
		if fake.closedReqs[i].SessionID == sid {
			copyReq := fake.closedReqs[i]
			closeReq = &copyReq
		}
	}
	fake.mu.Unlock()
	if closeReq == nil || closeReq.Client != client || closeReq.Generation != gen {
		t.Fatalf("late close changed generation: %+v", closeReq)
	}
	waitWarmCond(t, 3*time.Second, "deferred genuine discovery resumes", func() bool { _, err := srv.store.GetSession(context.Background(), "external"); return err == nil })
	if _, err := srv.store.GetSession(context.Background(), sid); err == nil {
		t.Fatal("late session reappeared")
	}
}

func TestHardeningUnknownExitFenceSurvivesRestart(t *testing.T) {
	fake := newWarmFakeACP()
	gate := make(chan struct{})
	release := hardeningRelease(gate)
	defer release()
	started := make(chan string, 1)
	fake.onNewFn = func(pool, cwd, sid string, _ []string, _ func(string, any)) *acp.RPCError {
		fake.mu.Lock()
		fake.listItems = append(fake.listItems, acp.SessionListItem{SessionID: sid, Cwd: cwd, Pool: pool, UpdatedAt: time.Now().UTC()})
		fake.mu.Unlock()
		started <- sid
		<-gate
		return nil
	}
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 1), []string{"p1"}, fake, nil, false)
	srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"])
	sid := hardeningReceive(t, started)
	srv.warmPool.mu.Lock()
	srv.warmPool.shuttingDown = true
	srv.warmPool.mu.Unlock()
	fake.crashPool(acp.PoolStandard)
	waitWarmCond(t, 3*time.Second, "lost response fence persisted", func() bool {
		pools, err := srv.store.ListACPDiscoveryQuarantines(context.Background())
		return err == nil && slices.Contains(pools, acp.PoolStandard)
	})
	restarted := New(Options{Config: srv.cfg, Store: srv.store, ProcessFactory: fake.factory()})
	t.Cleanup(restarted.Shutdown)
	if !restarted.acpMgr.IsDiscoveryPermanentlyQuarantined(acp.PoolStandard) {
		t.Fatal("restart lost discovery isolation before reconciliation")
	}
	// First clean sync after restart retires the pre-crash unknown SID and clears pool-wide quarantine.
	if err := restarted.syncSessionsFromACP(context.Background(), true); err != nil {
		t.Fatal(err)
	}
	if _, err := restarted.store.GetSession(context.Background(), sid); err == nil {
		t.Fatal("lost SID imported after reconciliation sync")
	}
	if restarted.acpMgr.IsDiscoveryPermanentlyQuarantined(acp.PoolStandard) {
		t.Fatal("pool discovery quarantine was not cleared after clean reconciliation")
	}
	pools, err := restarted.store.ListACPDiscoveryQuarantines(context.Background())
	if err != nil || slices.Contains(pools, acp.PoolStandard) {
		t.Fatalf("persisted quarantine row remained after reconciliation: pools=%v err=%v", pools, err)
	}
	// Subsequent restart still excludes the retired pre-crash SID while discovering post-recovery sessions.
	fake.mu.Lock()
	fake.listItems = append(fake.listItems, acp.SessionListItem{
		SessionID: "post-recovery-external",
		Cwd:       dirs["p1"],
		Pool:      acp.PoolStandard,
		UpdatedAt: time.Now().UTC(),
	})
	fake.mu.Unlock()
	restartedAfter := New(Options{Config: srv.cfg, Store: srv.store, ProcessFactory: fake.factory()})
	t.Cleanup(restartedAfter.Shutdown)
	if err := restartedAfter.syncSessionsFromACP(context.Background(), true); err != nil {
		t.Fatal(err)
	}
	if _, err := restartedAfter.store.GetSession(context.Background(), sid); err == nil {
		t.Fatal("retired lost SID reappeared after second restart")
	}
	if _, err := restartedAfter.store.GetSession(context.Background(), "post-recovery-external"); err != nil {
		t.Fatalf("post-recovery external session was not discovered: %v", err)
	}
	release()
}

func TestHardeningCompletedNewDuringShutdownIsRetired(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 1), []string{"p1"}, fake, nil, false)
	received, gate := make(chan struct{}), make(chan struct{})
	release := hardeningRelease(gate)
	defer release()
	srv.warmPool.afterSessionNewFn = func() { close(received); <-gate }
	srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"])
	hardeningReceive(t, received)
	reqs := fake.getNewReqs()
	sid := reqs[0].SessionID
	shutdownDone := make(chan struct{})
	go func() { srv.warmPool.Shutdown(context.Background()); close(shutdownDone) }()
	waitWarmCond(t, 3*time.Second, "shutdown marked", func() bool { srv.warmPool.mu.Lock(); defer srv.warmPool.mu.Unlock(); return srv.warmPool.shuttingDown })
	release()
	hardeningReceive(t, shutdownDone)
	waitWarmCond(t, 3*time.Second, "completed new closed and retired", func() bool {
		ids, err := srv.store.ListRetiredACPSessions(context.Background())
		return err == nil && slices.Contains(ids, sid) && slices.Contains(fake.getClosedIDs(), sid)
	})
}

func TestHardeningPendingRetireFlushAndCommittedVeto(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 0), []string{"p1"}, fake, nil, false)
	meta, gen, err := srv.acpMgr.NewSessionInPoolWithGen(context.Background(), acp.PoolStandard, dirs["p1"], nil)
	if err != nil {
		t.Fatal(err)
	}
	client, _, pool := srv.acpMgr.SessionOwner(meta.SessionID)
	db, err := sql.Open("sqlite", filepath.Join(srv.cfg.Storage.DataDir, "bridge.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(`CREATE TRIGGER fail_retire BEFORE INSERT ON retired_acp_sessions BEGIN SELECT RAISE(FAIL, 'test-retire'); END;`); err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	if !srv.disposeSession(ctx, meta.SessionID, pool, gen, client, true) {
		t.Fatal("disposal did not acquire unused ID")
	}
	srv.cleanupMu.Lock()
	_, pending := srv.pendingRetireIDs[meta.SessionID]
	srv.cleanupMu.Unlock()
	if !pending {
		t.Fatal("failed retirement was dropped")
	}
	if _, err := db.Exec(`DROP TRIGGER fail_retire;`); err != nil {
		t.Fatal(err)
	}
	// Final shutdown flush runs after all disposal producers finish.
	srv.Shutdown()
	ids, err := srv.store.ListRetiredACPSessions(context.Background())
	if err != nil || !slices.Contains(ids, meta.SessionID) {
		t.Fatalf("shutdown missed pending retirement: %v %v", ids, err)
	}

	fake2 := newWarmFakeACP()
	_, srv2, _, dirs2 := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 0), []string{"p1"}, fake2, nil, false)
	committed, gen2, err := srv2.acpMgr.NewSessionInPoolWithGen(context.Background(), acp.PoolStandard, dirs2["p1"], nil)
	if err != nil {
		t.Fatal(err)
	}
	srv2.markACPSessionCommitted(committed.SessionID)
	client2, _, pool2 := srv2.acpMgr.SessionOwner(committed.SessionID)
	if srv2.disposeSession(ctx, committed.SessionID, pool2, gen2, client2, true) {
		t.Fatal("committed disposal was accepted")
	}
	if len(fake2.getClosedIDs()) != 0 || !srv2.acpMgr.IsSessionLive(committed.SessionID, pool2, gen2) {
		t.Fatal("veto still closed or forgot committed ID")
	}
}

func TestHardeningGenerationFenceAndNotReadyRecovery(t *testing.T) {
	fake := newWarmFakeACP()
	gate := make(chan struct{})
	release := hardeningRelease(gate)
	defer release()
	initStarted := make(chan struct{}, 1)
	fake.initErrFn = func(pool string, count int) *acp.RPCError {
		if pool == acp.PoolStandard && count == 2 {
			initStarted <- struct{}{}
			<-gate
		}
		return nil
	}
	_, srv, _, _ := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 1), []string{"p1"}, fake, nil, false)
	if _, err := srv.acpMgr.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	oldGen := srv.acpMgr.PoolGeneration(acp.PoolStandard)
	srv.warmPool.mu.Lock()
	srv.warmPool.backoffSchedule = []time.Duration{5 * time.Second}
	srv.warmPool.mu.Unlock()
	fake.crashPool(acp.PoolStandard)
	waitWarmCond(t, 3*time.Second, "exit observed", func() bool {
		srv.warmPool.mu.Lock()
		defer srv.warmPool.mu.Unlock()
		return srv.warmPool.invalidatedGen[acp.PoolStandard] == oldGen
	})
	srv.warmPool.mu.Lock()
	srv.warmPool.stopRecoveryLocked()
	srv.warmPool.mu.Unlock()
	started := make(chan error, 1)
	go func() { _, err := srv.acpMgr.Start(context.Background()); started <- err }()
	hardeningReceive(t, initStarted)
	newGen := srv.acpMgr.PoolGeneration(acp.PoolStandard)
	var canceled atomic.Int64
	slot := &warmSlot{id: 1, pool: acp.PoolStandard, poolGen: newGen, state: warmStateWarming, done: make(chan struct{}), cancel: func() { canceled.Add(1) }}
	srv.warmPool.mu.Lock()
	srv.warmPool.slots = append(srv.warmPool.slots, slot)
	srv.warmPool.mu.Unlock()
	srv.warmPool.HandleUnexpectedExit(acp.PoolStandard, oldGen)
	srv.warmPool.mu.Lock()
	recovering := srv.warmPool.recovering
	retained := len(srv.warmPool.slots) == 1 && !slot.evicted
	srv.warmPool.mu.Unlock()
	if !recovering || !retained || canceled.Load() != 0 || srv.acpMgr.IsPoolReady(acp.PoolStandard) {
		t.Fatalf("new unready generation mishandled: recovery=%v retained=%v", recovering, retained)
	}
	release()
	if err := hardeningReceive(t, started); err != nil {
		t.Fatal(err)
	}
}

func TestHardeningRecoveryPendingAtomicContinuation(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, _ := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 1), nil, fake, nil, false)
	if _, err := srv.acpMgr.Start(context.Background()); err != nil {
		t.Fatal(err)
	}
	var attempts atomic.Int64
	continued := make(chan struct{}, 1)
	srv.warmPool.backoffSchedule = []time.Duration{time.Millisecond}
	srv.warmPool.beforeRecoveryReleaseFn = func() {
		if attempts.Add(1) == 1 {
			srv.warmPool.startRecoveryLoop()
		} else {
			continued <- struct{}{}
		}
	}
	srv.warmPool.startRecoveryLoop()
	hardeningReceive(t, continued)
	waitWarmCond(t, 3*time.Second, "recovery ownership released", func() bool {
		srv.warmPool.mu.Lock()
		defer srv.warmPool.mu.Unlock()
		return !srv.warmPool.recovering && !srv.warmPool.recoveryPending
	})
	if attempts.Load() != 2 {
		t.Fatalf("pending recovery lost or duplicated: %d", attempts.Load())
	}
}

func TestHardeningStatusAndCommandRevisions(t *testing.T) {
	fake := newWarmFakeACP()
	_, srv, _, _ := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 0), nil, fake, nil, false)
	srv.onACPServerStatusSeq(true, acp.AuthStatusAuthenticated, 2)
	srv.onACPServerStatusSeq(true, acp.AuthStatusUnauthenticated, 1)
	if srv.warmPool.Snapshot().PausedReason != "" || srv.lastStatusSeq != 2 {
		t.Fatal("old auth status won")
	}
	commandsA := []acp.AvailableCommand{{Name: "latest"}}
	srv.publishCommands("logical", "backing-a", nil, 1, commandsA, 2)
	before, err := srv.store.ListSessionEvents(context.Background(), "logical", 0, 100)
	if err != nil {
		t.Fatal(err)
	}
	srv.publishCommands("logical", "backing-a", nil, 1, []acp.AvailableCommand{{Name: "obsolete"}}, 1)
	after, err := srv.store.ListSessionEvents(context.Background(), "logical", 0, 100)
	if err != nil || len(after) != len(before) {
		t.Fatalf("obsolete commands published: %v %d -> %d", err, len(before), len(after))
	}
	srv.publishCommands("logical", "backing-b", nil, 1, []acp.AvailableCommand{{Name: "new-backing"}}, 1)
	srv.commandsMu.Lock()
	emitted := srv.lastEmittedCommands["logical"]
	srv.commandsMu.Unlock()
	if emitted.backing != "backing-b" || emitted.rev != 1 {
		t.Fatalf("alias revision did not reset: %+v", emitted)
	}
}

func TestHardeningStage2CreateDoesNotHoldDiscovery(t *testing.T) {
	for _, operation := range []string{"fork", "rewind", "btw"} {
		t.Run(operation, func(t *testing.T) {
			fake := newWarmFakeACP()
			fake.emitCmdsBeforeID = true
			ts, srv, token, _ := setupWarmPoolTestEnv(t, hardeningPoolConfig(0, 0), []string{"p1"}, fake, nil, false)
			created := doReq(t, "POST", ts.URL+"/api/v1/sessions", token, strings.NewReader(`{"project_id":"p1"}`), "application/json")
			var body struct {
				SessionID string `json:"session_id"`
			}
			err := json.NewDecoder(created.Body).Decode(&body)
			created.Body.Close()
			if err != nil || created.StatusCode != http.StatusCreated {
				t.Fatalf("parent create: %v %d", err, created.StatusCode)
			}
			target, err := srv.store.AppendEvent(context.Background(), body.SessionID, "turn.started", map[string]any{"user_message": "original"})
			if err != nil {
				t.Fatal(err)
			}
			gate, entered := make(chan struct{}), make(chan struct{}, 1)
			release := hardeningRelease(gate)
			defer release()
			fake.mu.Lock()
			fake.onNewFn = func(string, string, string, []string, func(string, any)) *acp.RPCError {
				entered <- struct{}{}
				<-gate
				return nil
			}
			fake.mu.Unlock()
			requestBody := fmt.Sprintf(`{"up_to_seq":%d}`, target.Seq)
			if operation == "rewind" {
				requestBody = fmt.Sprintf(`{"target_seq":%d}`, target.Seq)
			}
			if operation == "btw" {
				requestBody = `{"question":"quick"}`
			}
			type result struct {
				status int
				data   []byte
				err    error
			}
			returned := make(chan result, 1)
			go func() {
				ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
				defer cancel()
				req, err := http.NewRequestWithContext(ctx, "POST", ts.URL+"/api/v1/sessions/"+body.SessionID+"/"+operation, strings.NewReader(requestBody))
				if err != nil {
					returned <- result{err: err}
					return
				}
				req.Header.Set("Authorization", "Bearer "+token)
				req.Header.Set("Content-Type", "application/json")
				resp, err := http.DefaultClient.Do(req)
				if err != nil {
					returned <- result{err: err}
					return
				}
				var decoded json.RawMessage
				err = json.NewDecoder(resp.Body).Decode(&decoded)
				resp.Body.Close()
				returned <- result{status: resp.StatusCode, data: decoded, err: err}
			}()
			hardeningReceive(t, entered)
			if !srv.acpDiscoveryMu.TryLock() {
				t.Fatal("session/new held discovery writer lock")
			}
			srv.acpDiscoveryMu.Unlock()
			if count, _ := srv.sessionCreateSnapshot(); count == 0 {
				t.Fatal("stage2 creation was not counted")
			}
			release()
			res := hardeningReceive(t, returned)
			if res.err != nil || res.status >= 400 {
				t.Fatalf("%s failed: %d %v %s", operation, res.status, res.err, res.data)
			}
			if operation != "btw" {
				logical := body.SessionID
				if operation == "fork" {
					var fork struct {
						SessionID string `json:"session_id"`
					}
					if err := json.Unmarshal(res.data, &fork); err != nil {
						t.Fatal(err)
					}
					logical = fork.SessionID
				}
				events, err := srv.store.ListSessionEvents(context.Background(), logical, 0, 100)
				if err != nil {
					t.Fatal(err)
				}
				if len(events) == 0 || !strings.Contains(string(events[len(events)-1].Payload), "available_commands") {
					t.Fatalf("%s did not replay commands after its commit event", operation)
				}
			}
		})
	}
}

func TestHardeningTerminalCloseRPCErrorReleasesWarmResource(t *testing.T) {
	fake := newWarmFakeACP()
	fake.closeErrFn = func(sid string) *acp.RPCError {
		return &acp.RPCError{Code: -32601, Message: "session/close unsupported"}
	}
	_, srv, _, dirs := setupWarmPoolTestEnv(t, hardeningPoolConfig(1, 0), []string{"p1", "p2"}, fake, nil, false)
	if st := srv.warmPool.Hint(acp.PoolStandard, "p1", dirs["p1"]); st != "queued" {
		t.Fatalf("expected p1 queued, got %s", st)
	}
	waitWarmCond(t, 3*time.Second, "p1 ready", func() bool {
		return srv.warmPool.Snapshot().ReadyCount == 1
	})
	if st := srv.warmPool.Hint(acp.PoolStandard, "p2", dirs["p2"]); st != "queued" {
		t.Fatalf("expected p2 queued evicting p1, got %s", st)
	}
	waitWarmCond(t, 3*time.Second, "p2 ready after terminal close RPCError released resource", func() bool {
		snap := srv.warmPool.Snapshot()
		return snap.ReadyCount == 1 && len(snap.Slots) == 1 && snap.Slots[0].ProjectID == "p2"
	})
}
