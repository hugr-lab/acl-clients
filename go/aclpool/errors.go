package aclpool

import (
	"context"
	"errors"
	"strings"

	"github.com/apache/arrow-adbc/go/adbc"
	"google.golang.org/grpc/codes"

	"github.com/hugr-lab/acl-clients/go/aclauth"
)

// What a call's error is, for errors.Is; the error itself stays the node's.
var (
	ErrClosed = errors.New("the pool is closed")
	// ErrActAs: the pool may not act for this user - none of the user's roles, or an administering one.
	ErrActAs = errors.New("the pool may not act for the user")
	// ErrUserToken: the user's token is refused - expired, or of an issuer or client the node does not trust.
	ErrUserToken = errors.New("the user's token is refused")
	// ErrExchangeRefused: the identity provider refused to exchange the user's token.
	ErrExchangeRefused = aclauth.ErrExchangeRefused
	// ErrIdPNotChosen: the node offers several identity providers, or none, and Config.Issuer names none.
	ErrIdPNotChosen = aclauth.ErrIdPNotChosen
	// ErrSessionLost: the session is gone and was discarded; whether the statement ran is not known.
	ErrSessionLost = errors.New("the session is lost")
	// ErrDraining: the node is draining; the next acquire opens a session elsewhere.
	ErrDraining = errors.New("the node is draining")
	// ErrReleased: the lease was released.
	ErrReleased = errors.New("the lease is released")
	// ErrSessionState: a lease acting for a user runs no transaction and changes no session option.
	ErrSessionState = errors.New("the session is the pool's")
)

type kindError struct {
	err  error
	kind []error
}

func (e *kindError) Error() string   { return e.err.Error() }
func (e *kindError) Unwrap() []error { return append([]error{e.err}, e.kind...) }

// classify types a call's error; credential is why the call's credentials could not be had, when that is the cause.
func classify(err, credential error) error {
	if err == nil {
		return nil
	}
	if credential != nil {
		kinds := []error{credential}
		if errors.Is(credential, aclauth.ErrTokenExpired) {
			kinds = append(kinds, ErrUserToken)
		}
		return &kindError{err, kinds}
	}
	var e adbc.Error
	if !errors.As(err, &e) {
		return err
	}
	switch code := codes.Code(e.VendorCode); {
	case code == codes.Unavailable && strings.Contains(e.Msg, "draining"):
		return &kindError{err, []error{ErrDraining, ErrSessionLost}}
	case code == codes.Unavailable, strings.Contains(e.Msg, "no longer usable - reconnect"):
		return &kindError{err, []error{ErrSessionLost}}
	case strings.Contains(e.Msg, "acl: act_as - ") &&
		(strings.Contains(e.Msg, "statement run for a user") || strings.Contains(e.Msg, "pool session")):
		return &kindError{err, []error{ErrSessionState}} // a transaction, SET, USE under a user
	case code == codes.PermissionDenied && strings.Contains(e.Msg, "act_as: the user's token is refused"):
		return &kindError{err, []error{ErrUserToken}}
	case code == codes.PermissionDenied && strings.Contains(e.Msg, "acl: act_as"):
		return &kindError{err, []error{ErrActAs}}
	}
	return err
}

func interrupted(err error) bool {
	return errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded)
}

func isLost(err error) bool { return errors.Is(err, ErrSessionLost) }
