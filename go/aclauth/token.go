package aclauth

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"time"
)

// TokenSource answers the bearer for a call, renewing it ahead of its expiry. Safe for concurrent use.
type TokenSource interface {
	Token(ctx context.Context) (string, error)
}

// TokenFunc is the caller's own source, asked for every call.
type TokenFunc func(ctx context.Context) (string, error)

func (f TokenFunc) Token(ctx context.Context) (string, error) { return f(ctx) }

// Tokens is a bearer and what renews it.
type Tokens struct {
	Bearer   string
	Expiry   time.Time // zero: unknown
	refresh  string
	obtained time.Time
}

// String keeps a bearer out of a log.
func (Tokens) String() string   { return "Tokens(…)" }
func (Tokens) GoString() string { return "Tokens(…)" }

func newTokens(bearer string) Tokens {
	claims, _ := ParseClaims(bearer)
	return Tokens{Bearer: bearer, Expiry: claims.Expiry, obtained: time.Now()}
}

const (
	maxMargin   = time.Minute      // how long before its expiry a token is renewed, at most
	unknownKept = time.Minute      // how long a token that does not say its expiry is kept
	fileKept    = 30 * time.Second // how long a file's token is used before the file is read again
	retryAfter  = 5 * time.Second  // between attempts to renew a token that still works
)

func (t Tokens) valid(now time.Time) bool {
	if t.Bearer == "" {
		return false
	}
	if t.Expiry.IsZero() {
		return now.Before(t.obtained.Add(unknownKept))
	}
	return now.Before(t.Expiry)
}

// renewAt is a fifth of the lifetime before the expiry, a minute at most.
func (t Tokens) renewAt(kept time.Duration) time.Time {
	at := t.obtained.Add(unknownKept)
	if !t.Expiry.IsZero() {
		at = t.Expiry.Add(-min(maxMargin, t.Expiry.Sub(t.obtained)/5))
	}
	if kept > 0 && t.obtained.Add(kept).Before(at) {
		return t.obtained.Add(kept)
	}
	return at
}

// Renewing is a TokenSource over one way to sign in: one renewal at a time, a token that still works served meanwhile.
type Renewing struct {
	fetch func(ctx context.Context, previous Tokens, interactive bool) (Tokens, error)
	kept  time.Duration

	turn    chan struct{} // held by who renews; guards the fields below
	current chan Tokens   // of one element
	retryAt time.Time
}

func newRenewing(kept time.Duration, fetch func(context.Context, Tokens, bool) (Tokens, error)) *Renewing {
	r := &Renewing{fetch: fetch, kept: kept, turn: make(chan struct{}, 1), current: make(chan Tokens, 1)}
	r.current <- Tokens{}
	return r
}

func (r *Renewing) load() Tokens {
	t := <-r.current
	r.current <- t
	return t
}

// Token answers a working bearer. It never opens a browser: a person's sign-in is SignIn's.
func (r *Renewing) Token(ctx context.Context) (string, error) { return r.token(ctx, false) }

// SignIn makes sure of a working bearer, asking the person when the flow is a person's.
func (r *Renewing) SignIn(ctx context.Context) error {
	_, err := r.token(ctx, true)
	return err
}

func (r *Renewing) token(ctx context.Context, interactive bool) (string, error) {
	t, now := r.load(), time.Now()
	if t.Bearer != "" && now.Before(t.renewAt(r.kept)) {
		return t.Bearer, nil
	}
	if t.valid(now) {
		select {
		case r.turn <- struct{}{}:
		default:
			return t.Bearer, nil // somebody renews it, and it still works
		}
	} else {
		select {
		case r.turn <- struct{}{}:
		case <-ctx.Done():
			return "", ctx.Err()
		}
	}
	defer func() { <-r.turn }()
	t, now = r.load(), time.Now()
	if t.Bearer != "" && now.Before(t.renewAt(r.kept)) {
		return t.Bearer, nil
	}
	if t.valid(now) && now.Before(r.retryAt) {
		return t.Bearer, nil
	}
	fresh, err := r.fetch(ctx, t, interactive)
	if err == nil && !fresh.valid(time.Now()) {
		err = fmt.Errorf("%w: a sign-in answered an expired one", ErrTokenExpired)
	}
	if err != nil {
		if t.valid(time.Now()) {
			r.retryAt = time.Now().Add(retryAfter)
			return t.Bearer, nil
		}
		return "", err
	}
	<-r.current
	r.current <- fresh
	return fresh.Bearer, nil
}

// Workload is the workload's own token used directly: the node trusts its issuer.
func Workload(source Source) *Renewing {
	return newRenewing(fileKept, func(ctx context.Context, _ Tokens, _ bool) (Tokens, error) {
		if source == nil {
			return Tokens{}, errNoSource
		}
		bearer, err := source.Read(ctx)
		if err != nil {
			return Tokens{}, fmt.Errorf("the workload's token: %w", err)
		}
		t := newTokens(bearer)
		if !t.valid(time.Now()) {
			return Tokens{}, fmt.Errorf("%w: the workload's token in %s", ErrTokenExpired, source)
		}
		return t, nil
	})
}

// ClientCredentials signs a service account in at the identity provider. scope may be empty.
func ClientCredentials(idp *IdP, clientID string, auth ClientAuth, scope string) *Renewing {
	return newRenewing(0, func(ctx context.Context, _ Tokens, _ bool) (Tokens, error) {
		form := url.Values{"grant_type": {"client_credentials"}}
		setIf(form, "client_id", clientID)
		setIf(form, "scope", scope)
		if err := auth.apply(ctx, form); err != nil {
			return Tokens{}, err
		}
		return idp.grant(ctx, form, "the client credentials", ErrRefused)
	})
}

// PasswordConfig is a password sign-in at the door.
type PasswordConfig struct {
	User     string
	Password Source
	Account  Account // auto when empty
	Issuer   string  // for an identity provider's account: which, when the node has several
	Client   string
}

// Password has the door judge a user's password; it is read again at each sign-in.
func Password(door Door, config PasswordConfig) *Renewing {
	return newRenewing(0, func(ctx context.Context, _ Tokens, _ bool) (Tokens, error) {
		if config.User == "" || config.Password == nil {
			return Tokens{}, errors.New("a password sign-in needs a user and a password")
		}
		password, err := config.Password.Read(ctx)
		if err != nil {
			return Tokens{}, fmt.Errorf("the password of %s: %w", config.User, err)
		}
		bearer, err := door.passwordSignIn(ctx, config.Account, config.Issuer, config.Client, config.User, password)
		if err != nil {
			return Tokens{}, err
		}
		return newTokens(bearer), nil
	})
}

// NativeUser signs a user of the node's own in.
func NativeUser(door Door, user string, password Source) *Renewing {
	return Password(door, PasswordConfig{User: user, Password: password, Account: AccountNative})
}
