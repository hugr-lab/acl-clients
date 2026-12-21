package aclpool

import (
	"context"
	"errors"
	"fmt"
	"sync"
	"time"

	"github.com/apache/arrow-go/v18/arrow/array"

	"github.com/hugr-lab/acl-clients/go/acladbc"
	"github.com/hugr-lab/acl-clients/go/aclauth"
)

// Pool is N durable sessions of the service's principal. Safe for concurrent use.
type Pool struct {
	config    Config
	connect   acladbc.Config
	exchanger *aclauth.Exchanger
	slots     chan struct{} // one per lease and per session being checked
	stop      context.CancelFunc
	stopped   context.Context
	work      sync.WaitGroup

	mu      sync.Mutex
	closed  bool
	idle    []*session // the least recently used first
	total   int        // idle, leased and being opened
	suspect time.Time  // when a session was last lost: an idle one not heard of since is asked first
	stat    Stat
}

// session is one Flight session on a node.
type session struct {
	conn    *acladbc.Conn
	created time.Time
	used    time.Time
	heard   time.Time // when the node last answered it
	user    userKey   // whom it served last
}

type userKey struct{ issuer, subject string }

// Stat is what a pool has and has done.
type Stat struct {
	Total, Idle, Leased, Max int

	Acquires        int64         // leases given
	ActingAcquires  int64         // of them for a user
	WaitedAcquires  int64         // of them that waited for a lease to end
	WaitTime        time.Duration // of those that waited
	AffinityHits    int64         // for a user, on the session that served the user last
	Opened          int64         // sessions opened
	Replaced        int64         // sessions discarded as lost
	Exchanges       int64         // tokens exchanged at the identity provider
	ExchangesServed int64         // served from memory
}

// New signs the pool in and opens its first session, so what is wrong with the configuration is New's error.
func New(ctx context.Context, config Config) (*Pool, error) {
	if config.Principal.build == nil {
		return nil, errors.New("aclpool: no Principal: whom does the pool sign in as?")
	}
	if config.MaxConns <= 0 {
		config.MaxConns = 4
	}
	for value, fallback := range map[*time.Duration]time.Duration{&config.HealthCheckPeriod: 5 * time.Minute,
		&config.MaxConnLifetime: time.Hour, &config.MaxConnIdleTime: 30 * time.Minute} {
		if *value <= 0 {
			*value = fallback
		}
	}
	if config.MinConns > config.MaxConns {
		return nil, fmt.Errorf("aclpool: MinConns %d is above MaxConns %d", config.MinConns, config.MaxConns)
	}
	door := aclauth.Door{URI: config.URI, CAFile: config.CAFile, SkipVerify: config.SkipVerify}
	idp, err := aclauth.NewIdP(door, config.Issuer)
	if err != nil {
		return nil, fmt.Errorf("aclpool: %w", err)
	}
	p := &Pool{config: config, slots: make(chan struct{}, config.MaxConns)}
	if config.UserTokens != nil {
		if p.exchanger, err = config.UserTokens.build(config.Principal, idp); err != nil {
			return nil, err
		}
		if _, err := idp.Issuer(ctx); err != nil {
			return nil, fmt.Errorf("aclpool: %w", err)
		}
	}
	// the exchange is the lease's: it needs the exchanged token's user before the call
	p.connect = acladbc.Config{Door: door, Principal: config.Principal.build(door, idp), Options: config.Options,
		Allocator: config.Allocator, Logger: config.Logger}
	p.stopped, p.stop = context.WithCancel(context.Background())
	first, err := p.open(ctx)
	if err != nil {
		p.stop()
		return nil, fmt.Errorf("aclpool: %w", classify(err, nil))
	}
	p.total, p.idle = 1, []*session{first}
	p.work.Go(p.maintain)
	return p, nil
}

func (p *Pool) open(ctx context.Context) (*session, error) {
	conn, err := acladbc.Open(ctx, p.connect)
	if err != nil {
		return nil, err
	}
	p.mu.Lock()
	p.stat.Opened++
	p.mu.Unlock()
	now := time.Now()
	return &session{conn: conn, created: now, used: now, heard: now}, nil
}

// Acquire leases a session until its Release; it waits, by ctx, while all are leased.
func (p *Pool) Acquire(ctx context.Context, options ...AcquireOption) (*Conn, error) {
	var a acquire
	for _, option := range options {
		option(&a)
	}
	var user *leaseUser
	var key userKey
	if a.acting {
		if a.user == nil {
			return nil, fmt.Errorf("aclpool: %w: none was given", ErrUserToken)
		}
		// before a session is taken: the exchange is the identity provider's time, not the session's
		user = &leaseUser{source: a.user, exchanger: p.exchanger}
		token, err := user.Token(ctx)
		if err != nil {
			return nil, fmt.Errorf("aclpool: %w", classify(err, err))
		}
		claims, _ := aclauth.ParseClaims(token)
		key = userKey{claims.Issuer, claims.Subject}
	}
	start, waited := time.Now(), false
	select {
	case p.slots <- struct{}{}:
	default:
		waited = true
		select {
		case p.slots <- struct{}{}:
		case <-ctx.Done():
			return nil, fmt.Errorf("aclpool: every session is leased: %w", ctx.Err())
		case <-p.stopped.Done():
			return nil, fmt.Errorf("aclpool: %w", ErrClosed)
		}
	}
	s, hit, err := p.take(ctx, key)
	if err != nil {
		<-p.slots
		return nil, fmt.Errorf("aclpool: %w", classify(err, nil))
	}
	if user != nil {
		if err := s.conn.ActAs(user); err != nil {
			p.put(s, true)
			return nil, err
		}
	}
	s.user = key
	p.mu.Lock()
	defer p.mu.Unlock()
	p.stat.Acquires++
	if user != nil {
		p.stat.ActingAcquires++
		if hit {
			p.stat.AffinityHits++
		}
	}
	if waited {
		p.stat.WaitedAcquires++
		p.stat.WaitTime += time.Since(start)
	}
	return &Conn{pool: p, session: s, user: user}, nil
}

// take answers an idle session, or a new one; the caller holds a slot.
func (p *Pool) take(ctx context.Context, key userKey) (s *session, hit bool, err error) {
	for {
		p.mu.Lock()
		if p.closed {
			p.mu.Unlock()
			return nil, false, ErrClosed
		}
		if len(p.idle) == 0 {
			p.total++
			p.mu.Unlock()
			if s, err = p.open(ctx); err != nil {
				p.gone(false)
			}
			return s, false, err
		}
		at := 0 // the least recently used: the others may still be some other user's
		hit = false
		if !p.config.NoAffinity && key.subject != "" {
			for i := len(p.idle) - 1; i >= 0; i-- {
				if p.idle[i].user == key {
					at, hit = i, true
					break
				}
			}
		}
		s = p.idle[at]
		p.idle = append(p.idle[:at], p.idle[at+1:]...)
		suspect := !s.heard.After(p.suspect) && !p.suspect.IsZero() // the same tick of a coarse clock: not known
		p.mu.Unlock()
		if !suspect {
			return s, hit, nil
		}
		if err := s.conn.Touch(ctx); err != nil {
			p.discard(s, !interrupted(err))
			if ctx.Err() != nil {
				return nil, false, ctx.Err()
			}
			continue
		}
		s.heard = time.Now()
		return s, hit, nil
	}
}

// put gives a leased session back, or up; the caller's slot with it.
func (p *Pool) put(s *session, healthy bool) {
	defer func() { <-p.slots }()
	if err := s.conn.ActAs(nil); err != nil {
		healthy = false
	}
	p.mu.Lock()
	if healthy && !p.closed && time.Since(s.created) < p.config.MaxConnLifetime {
		s.used = time.Now()
		p.idle = append(p.idle, s)
		p.mu.Unlock()
		return
	}
	p.mu.Unlock()
	p.discard(s, false)
}

// gone counts a session out.
func (p *Pool) gone(lost bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.total--
	if lost {
		p.stat.Replaced++
		p.suspect = time.Now()
	}
}

// discard ends a session that is out of the idle list.
func (p *Pool) discard(s *session, lost bool) {
	p.gone(lost)
	p.mu.Lock()
	waited := !p.closed // Close waits for what began before it
	if waited {
		p.work.Add(1)
	}
	p.mu.Unlock()
	go func() {
		if waited {
			defer p.work.Done()
		}
		s.end()
	}()
}

// end closes the session; a node that does not answer is not waited for.
func (s *session) end() {
	done := make(chan struct{})
	go func() {
		defer close(done)
		_ = s.conn.Close()
	}()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
	}
}

// Query runs one statement on a session of its own lease, given back when the reader is released.
func (p *Pool) Query(ctx context.Context, option AcquireOption, sql string, args ...any) (array.RecordReader, error) {
	var options []AcquireOption
	if option != nil {
		options = append(options, option)
	}
	conn, err := p.Acquire(ctx, options...)
	if err != nil {
		return nil, err
	}
	rows, err := conn.query(ctx, conn.Release, sql, args)
	if err != nil {
		conn.Release()
		return nil, err
	}
	return rows, nil
}

// Exec is Query for a statement without a result; it answers the rows changed, -1 when the node does not say.
func (p *Pool) Exec(ctx context.Context, option AcquireOption, sql string, args ...any) (int64, error) {
	var options []AcquireOption
	if option != nil {
		options = append(options, option)
	}
	conn, err := p.Acquire(ctx, options...)
	if err != nil {
		return 0, err
	}
	defer conn.Release()
	return conn.Exec(ctx, sql, args...)
}

// Stat answers the pool's counts.
func (p *Pool) Stat() Stat {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := p.stat
	out.Total, out.Idle, out.Leased, out.Max = p.total, len(p.idle), p.total-len(p.idle), p.config.MaxConns
	if p.exchanger != nil {
		out.Exchanges, out.ExchangesServed = p.exchanger.Stats()
	}
	return out
}

// Close ends the idle sessions and waits for them; a leased one ends at its Release.
func (p *Pool) Close() {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return
	}
	p.closed = true
	idle := p.idle
	p.idle = nil
	p.mu.Unlock()
	p.stop()
	var ends sync.WaitGroup
	for _, s := range idle {
		p.gone(false)
		ends.Go(s.end)
	}
	ends.Wait()
	p.work.Wait()
}

func (p *Pool) maintain() {
	tick := time.NewTicker(min(p.config.HealthCheckPeriod, p.config.MaxConnIdleTime, p.config.MaxConnLifetime) / 2)
	defer tick.Stop()
	for {
		p.check()
		select {
		case <-p.stopped.Done():
			return
		case <-tick.C:
		}
	}
}

// check closes what is old or too many, touches what is idle, and opens what MinConns lacks.
func (p *Pool) check() {
	now := time.Now()
	var old, quiet []*session
	p.mu.Lock()
	kept := p.idle[:0:0]
	for _, s := range p.idle {
		spare := p.total-len(old) > p.config.MinConns
		switch {
		case now.Sub(s.created) >= p.config.MaxConnLifetime, spare && now.Sub(s.used) >= p.config.MaxConnIdleTime:
			old = append(old, s)
		case now.Sub(s.heard) >= p.config.HealthCheckPeriod/2:
			select {
			case p.slots <- struct{}{}: // checked as a lease is: an acquire never finds fewer sessions than slots
				quiet = append(quiet, s)
			default:
				kept = append(kept, s)
			}
		default:
			kept = append(kept, s)
		}
	}
	p.idle = kept
	p.mu.Unlock()
	for _, s := range old {
		p.discard(s, false)
	}
	var checks sync.WaitGroup
	for _, s := range quiet {
		checks.Go(func() {
			defer func() { <-p.slots }()
			ctx, cancel := context.WithTimeout(p.stopped, 30*time.Second)
			defer cancel()
			if err := s.conn.Touch(ctx); err != nil {
				p.discard(s, p.stopped.Err() == nil)
				return
			}
			s.heard = time.Now()
			p.mu.Lock()
			if !p.closed {
				p.idle = append([]*session{s}, p.idle...)
				p.mu.Unlock()
				return
			}
			p.mu.Unlock()
			p.discard(s, false)
		})
	}
	checks.Wait()
	for p.stopped.Err() == nil {
		p.mu.Lock()
		lacks := !p.closed && p.total < p.config.MinConns
		if lacks {
			select {
			case p.slots <- struct{}{}:
				p.total++
			default:
				lacks = false
			}
		}
		p.mu.Unlock()
		if !lacks {
			return
		}
		ctx, cancel := context.WithTimeout(p.stopped, 30*time.Second)
		s, err := p.open(ctx)
		cancel()
		if err != nil {
			p.gone(false)
			<-p.slots
			return // the next check tries again
		}
		p.put(s, true)
	}
}
