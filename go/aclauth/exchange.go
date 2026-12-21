package aclauth

import (
	"container/list"
	"context"
	"crypto/sha256"
	"errors"
	"fmt"
	"net/url"
	"sync"
	"sync/atomic"
	"time"
)

// ExchangeConfig exchanges a user's token for the user's token for the platform (RFC 8693).
type ExchangeConfig struct {
	IdP      *IdP
	ClientID string
	Auth     ClientAuth
	Audience string // the platform's
	Scope    string
	// SubjectTokenType is an access token's when empty.
	SubjectTokenType string
	// Params are further form fields an identity provider's own variant asks for.
	Params map[string]string
	// MaxEntries bounds the tokens kept in memory; 1024 when zero.
	MaxEntries int
}

// Exchanger keeps what it exchanged in memory, by a hash of the user's token, until shortly before the earlier of the
// two tokens' expiry.
type Exchanger struct {
	config ExchangeConfig

	mu      sync.Mutex
	entries map[[sha256.Size]byte]*list.Element
	recent  *list.List // of *exchanged, the last used first

	made, served atomic.Int64
}

type exchanged struct {
	key    [sha256.Size]byte
	turn   chan struct{} // one exchange of a token at a time
	tokens Tokens        // guarded by turn
}

// NewExchanger checks the configuration; the identity provider is asked at the first exchange.
func NewExchanger(config ExchangeConfig) (*Exchanger, error) {
	if config.IdP == nil {
		return nil, errors.New("a token exchange needs an identity provider")
	}
	if config.Auth.source == nil {
		return nil, errors.New("a token exchange needs a client that can prove itself: a secret or an assertion")
	}
	if config.MaxEntries <= 0 {
		config.MaxEntries = 1024
	}
	if config.SubjectTokenType == "" {
		config.SubjectTokenType = typeAccess
	}
	for name := range config.Params {
		switch name {
		case "grant_type", "subject_token", "client_secret", "client_assertion":
			return nil, fmt.Errorf("the exchange's parameter %s is the library's own", name)
		}
	}
	return &Exchanger{config: config, entries: map[[sha256.Size]byte]*list.Element{}, recent: list.New()}, nil
}

// Stats answers the exchanges made at the identity provider and those served from memory.
func (e *Exchanger) Stats() (made, served int64) { return e.made.Load(), e.served.Load() }

// Exchange answers the platform's token for the user's.
func (e *Exchanger) Exchange(ctx context.Context, userToken string) (string, error) {
	if userToken == "" {
		return "", errors.New("no user token to exchange")
	}
	claims, _ := ParseClaims(userToken)
	if !claims.Expiry.IsZero() && !time.Now().Before(claims.Expiry) {
		return "", fmt.Errorf("%w: the user's", ErrTokenExpired)
	}
	entry := e.entry(sha256.Sum256([]byte(userToken)))
	select {
	case entry.turn <- struct{}{}:
	case <-ctx.Done():
		return "", ctx.Err()
	}
	defer func() { <-entry.turn }()
	if entry.tokens.Bearer != "" && time.Now().Before(entry.tokens.renewAt(0)) {
		e.served.Add(1)
		return entry.tokens.Bearer, nil
	}
	form := url.Values{"grant_type": {grantExch}, "subject_token": {userToken},
		"subject_token_type": {e.config.SubjectTokenType}, "requested_token_type": {typeAccess}}
	setIf(form, "client_id", e.config.ClientID)
	setIf(form, "audience", e.config.Audience)
	setIf(form, "scope", e.config.Scope)
	for name, value := range e.config.Params {
		form.Set(name, value)
	}
	if err := e.config.Auth.apply(ctx, form); err != nil {
		return "", err
	}
	tokens, err := e.config.IdP.grant(ctx, form, "the token exchange", ErrExchangeRefused)
	if err != nil {
		return "", err
	}
	tokens.refresh = "" // never kept: the user's own token is what renews this one
	if !claims.Expiry.IsZero() && (tokens.Expiry.IsZero() || claims.Expiry.Before(tokens.Expiry)) {
		tokens.Expiry = claims.Expiry
	}
	e.made.Add(1)
	entry.tokens = tokens
	return tokens.Bearer, nil
}

func (e *Exchanger) entry(key [sha256.Size]byte) *exchanged {
	e.mu.Lock()
	defer e.mu.Unlock()
	if element, ok := e.entries[key]; ok {
		e.recent.MoveToFront(element)
		return element.Value.(*exchanged)
	}
	entry := &exchanged{key: key, turn: make(chan struct{}, 1)}
	e.entries[key] = e.recent.PushFront(entry)
	for e.recent.Len() > e.config.MaxEntries {
		oldest := e.recent.Back()
		e.recent.Remove(oldest)
		delete(e.entries, oldest.Value.(*exchanged).key)
	}
	return entry
}
