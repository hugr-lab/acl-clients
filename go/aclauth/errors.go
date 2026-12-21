package aclauth

import (
	"errors"
	"fmt"
	"strings"
)

var (
	// ErrIdPNotChosen: the door offers no identity provider to sign in at, or several, and none was named.
	ErrIdPNotChosen = errors.New("the identity provider is not chosen")
	// ErrRefused: the identity provider or the door refused a sign-in.
	ErrRefused = errors.New("the sign-in was refused")
	// ErrExchangeRefused: the identity provider refused to exchange a user's token.
	ErrExchangeRefused = errors.New("the token exchange was refused")
	// ErrTokenExpired: a user's token has expired; it was not sent.
	ErrTokenExpired = errors.New("the token has expired")
	// ErrSignInAgain: a person's sign-in ran out and nothing renews it silently.
	ErrSignInAgain = errors.New("sign in again")
)

// NotChosenError is ErrIdPNotChosen with what the door offers.
type NotChosenError struct {
	// Offered names the issuers (or the clients, when What is "client"), as "name (url)".
	Offered []string
	What    string
	detail  string
}

func (e *NotChosenError) Error() string {
	if len(e.Offered) == 0 {
		return fmt.Sprintf("the node offers no %s to sign in with%s", e.What, e.detail)
	}
	return fmt.Sprintf("the node offers several %ss, name one: %s", e.What, strings.Join(e.Offered, ", "))
}

func (e *NotChosenError) Is(target error) bool { return target == ErrIdPNotChosen }

// IdPError is a refusal of a token endpoint: its OAuth error code, never its body.
type IdPError struct {
	What   string
	Code   string
	Status int
	kind   error
}

func (e *IdPError) Error() string {
	code := e.Code
	if code == "" {
		code = fmt.Sprintf("HTTP %d", e.Status)
	}
	return fmt.Sprintf("the identity provider refused %s: %s", e.What, code)
}

func (e *IdPError) Is(target error) bool { return target == e.kind }
