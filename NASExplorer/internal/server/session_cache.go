package server

import (
	"context"
	"strings"
	"sync"
	"time"

	"nasexplorer/internal/config"
	"nasexplorer/internal/nas"
)

const idleSessionTTL = 45 * time.Second

type cachedSession struct {
	mu       sync.Mutex
	sess     nas.Session
	cfgHash  string
	lastUsed time.Time
}

// sessionPool keeps at most one warm interactive browsing session per drive
// so clicking through NAS folders avoids repeating TCP/NTLM/SSH handshakes,
// and transparently reconnects once if an idle socket was closed by the NAS.
type sessionPool struct {
	opener nas.Opener
	mu     sync.Mutex
	items  map[string]*cachedSession
}

func newSessionPool(opener nas.Opener) *sessionPool {
	if opener == nil {
		opener = nas.Connect
	}
	return &sessionPool{
		opener: opener,
		items:  make(map[string]*cachedSession),
	}
}

func driveFingerprint(d config.DriveConfig) string {
	return strings.Join([]string{
		strings.ToLower(d.ID),
		d.Protocol,
		d.Host,
		string(rune(d.Port)),
		d.Username,
		d.Domain,
		d.Password,
	}, "|")
}

func (p *sessionPool) Invalidate(driveID string) {
	key := strings.ToLower(driveID)
	p.mu.Lock()
	cs, ok := p.items[key]
	if ok {
		delete(p.items, key)
	}
	p.mu.Unlock()
	if ok && cs != nil {
		cs.mu.Lock()
		if cs.sess != nil {
			_ = cs.sess.Close()
			cs.sess = nil
		}
		cs.mu.Unlock()
	}
}

func (p *sessionPool) CloseAll() {
	p.mu.Lock()
	items := p.items
	p.items = make(map[string]*cachedSession)
	p.mu.Unlock()
	for _, cs := range items {
		cs.mu.Lock()
		if cs.sess != nil {
			_ = cs.sess.Close()
			cs.sess = nil
		}
		cs.mu.Unlock()
	}
}

// Do executes fn on a warm Session for cfg, reconnecting once if a cached session errored.
func (p *sessionPool) Do(ctx context.Context, cfg config.DriveConfig, fn func(sess nas.Session) error) error {
	key := strings.ToLower(cfg.ID)
	fp := driveFingerprint(cfg)

	p.mu.Lock()
	cs, ok := p.items[key]
	if !ok {
		cs = &cachedSession{}
		p.items[key] = cs
	}
	p.mu.Unlock()

	cs.mu.Lock()
	defer cs.mu.Unlock()

	reused := false
	if cs.sess != nil && (cs.cfgHash != fp || time.Since(cs.lastUsed) > idleSessionTTL) {
		_ = cs.sess.Close()
		cs.sess = nil
	}
	if cs.sess == nil {
		s, err := p.opener(ctx, cfg)
		if err != nil {
			return err
		}
		cs.sess = s
		cs.cfgHash = fp
	} else {
		reused = true
	}

	err := fn(cs.sess)
	if err != nil && reused && ctx.Err() == nil {
		// Stale socket on idle NAS timeout: close and retry once on a fresh connection.
		_ = cs.sess.Close()
		cs.sess = nil
		s, derr := p.opener(ctx, cfg)
		if derr != nil {
			return err
		}
		cs.sess = s
		cs.cfgHash = fp
		err = fn(cs.sess)
	}
	if err == nil {
		cs.lastUsed = time.Now()
	}
	return err
}
