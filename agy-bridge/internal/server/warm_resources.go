package server

import (
	"context"
	"time"

	"agy-bridge/internal/acp"
)

type warmResource struct {
	pool   string
	client *acp.RPCClient
	gen    uint64
	sid    string
}

// Logical slots may queue behind an evicted resource; sending session/new is
// gated by this shared budget, including closing and abandoned old generations.
func (p *warmPool) acquireResource(ctx context.Context, sl *warmSlot) error {
	for {
		p.mu.Lock()
		for slot, resource := range p.resources {
			if resource.client != nil && resource.client.IsClosed() {
				p.releaseResourceLocked(slot)
			}
		}
		if sl.evicted || p.shuttingDown || p.reloading || p.pausedReason != "" || sl.epoch != p.reloadEpoch {
			p.mu.Unlock()
			return context.Canceled
		}
		if len(p.resources) < p.hardCap {
			p.resources[sl] = &warmResource{pool: sl.pool}
			p.mu.Unlock()
			return nil
		}
		changed := p.resourceChanged
		p.mu.Unlock()
		// A failed close retains its reservation until the original client dies.
		// The bounded waiter also notices a death whose callback is still queued.
		timer := time.NewTimer(100 * time.Millisecond)
		select {
		case <-ctx.Done():
			timer.Stop()
			return ctx.Err()
		case <-changed:
			timer.Stop()
		case <-timer.C:
		}
	}
}

func (p *warmPool) releaseResourceLocked(sl *warmSlot) {
	if _, exists := p.resources[sl]; !exists {
		return
	}
	delete(p.resources, sl)
	close(p.resourceChanged)
	p.resourceChanged = make(chan struct{})
}

func (p *warmPool) releaseSessionResource(sid string, client *acp.RPCClient, gen uint64) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for sl, resource := range p.resources {
		if resource.sid == sid && resource.client == client && resource.gen == gen {
			p.releaseResourceLocked(sl)
		}
	}
}

func (p *warmPool) sessionResourceOwner(sid string) (*acp.RPCClient, uint64, string) {
	p.mu.Lock()
	for _, resource := range p.resources {
		if resource.sid == sid {
			p.mu.Unlock()
			return resource.client, resource.gen, resource.pool
		}
	}
	p.mu.Unlock()
	return p.server.acpMgr.SessionOwner(sid)
}

func (p *warmPool) applyAuthStatus(auth string, seq uint64) bool {
	p.mu.Lock()
	if seq <= p.lastAuthSeq {
		p.mu.Unlock()
		return false
	}
	p.lastAuthSeq = seq
	p.mu.Unlock()
	switch auth {
	case acp.AuthStatusUnauthenticated:
		p.Pause(auth)
	case acp.AuthStatusAuthenticated:
		return p.Resume()
	}
	return false
}

func (p *warmPool) syncAuthFromManager() bool {
	ready, auth, seq := p.server.acpMgr.StatusWithSeq()
	return p.server.applyServerStatusSeq(ready, auth, seq)
}
