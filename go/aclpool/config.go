// Package aclpool is a service's pool of sessions on duckdb-acl nodes: a lease runs statements as the pool's own
// principal, or - [ActAs] - as a user whose token it carries (spec 018).
package aclpool

import (
	"context"
	"errors"
	"log/slog"
	"strings"
	"time"

	"github.com/apache/arrow-go/v18/arrow/memory"

	"github.com/hugr-lab/acl-clients/go/aclauth"
)

// Config is a pool's configuration. URI and Principal are required.
type Config struct {
	URI        string // grpc+tls://host:port - a node, or the platform's front
	CAFile     string // the node's CA, when it is not the system's
	SkipVerify bool   // a dev node's self-signed certificate

	// Issuer names the identity provider, by the node's name for it or its URL; empty takes the node's only one.
	Issuer string
	// Principal is who the pool is.
	Principal Principal
	// UserTokens exchanges users' tokens for the platform's; without it they are sent as they are.
	UserTokens *Exchange

	MaxConns int // 4 when zero
	MinConns int // kept open

	HealthCheckPeriod time.Duration // an idle session is touched this often; 5 minutes when zero
	MaxConnLifetime   time.Duration // a session is closed after it; an hour when zero
	MaxConnIdleTime   time.Duration // an idle session above MinConns is closed after it; 30 minutes when zero

	// NoAffinity has an acquire for a user take any idle session, not the one that served the user last.
	NoAffinity bool

	Options   map[string]string // the Flight SQL driver's own
	Allocator memory.Allocator
	Logger    *slog.Logger
}

// Source is where a credential is read, again at each sign-in.
type Source = aclauth.Source

// TokenFile reads a workload's token from a file: a Kubernetes projected token, a SPIFFE JWT-SVID, one Vault renders.
func TokenFile(path string) Source { return aclauth.File(path) }

// SecretFile reads a secret or a password from a file.
func SecretFile(path string) Source { return aclauth.File(path) }

// SecretEnv reads a secret from an environment variable - for a developer's machine.
func SecretEnv(name string) Source { return aclauth.Env(name) }

// GCP is the Google service account's identity token for an audience.
func GCP(audience string) Source { return aclauth.GCP(audience) }

// Azure is the managed identity's Entra token for an application; clientID picks a user-assigned identity.
func Azure(resource, clientID string) Source { return aclauth.Azure(resource, clientID) }

// ClientAuth proves an identity provider's client.
type ClientAuth = aclauth.ClientAuth

// Secret proves the client by its secret.
func Secret(source Source) ClientAuth { return aclauth.Secret(source) }

// Assertion proves the client by a workload's token: no secret exists.
func Assertion(source Source) ClientAuth { return aclauth.Assertion(source) }

// Principal is who a pool is: [Workload], [ClientCredentials], [NativeUser] or [Token].
type Principal struct {
	build    func(door aclauth.Door, idp *aclauth.IdP) aclauth.TokenSource
	clientID string // at the identity provider, when the principal is one there
	auth     *ClientAuth
}

// Workload is the workload's own token, used directly: the node trusts its issuer.
func Workload(token Source) Principal {
	return Principal{build: func(aclauth.Door, *aclauth.IdP) aclauth.TokenSource { return aclauth.Workload(token) }}
}

// ClientCredentials is a service account of the identity provider. A scope is asked for where the identity provider needs
// one: Microsoft Entra answers only "api://<the platform's application>/.default".
func ClientCredentials(clientID string, auth ClientAuth, scopes ...string) Principal {
	return Principal{clientID: clientID, auth: &auth, build: func(_ aclauth.Door, idp *aclauth.IdP) aclauth.TokenSource {
		return aclauth.ClientCredentials(idp, clientID, auth, strings.Join(scopes, " "))
	}}
}

// NativeUser is a user of the node's own.
func NativeUser(name string, password Source) Principal {
	return Principal{build: func(door aclauth.Door, _ *aclauth.IdP) aclauth.TokenSource {
		return aclauth.NativeUser(door, name, password)
	}}
}

// Token is the caller's own source of the pool's bearer, asked for every call.
func Token(source aclauth.TokenSource) Principal {
	return Principal{build: func(aclauth.Door, *aclauth.IdP) aclauth.TokenSource { return source }}
}

// Exchange exchanges each user's token at the identity provider for the user's token for the platform (RFC 8693). What
// it exchanged is kept in memory only.
type Exchange struct {
	Audience string // the platform's
	Scope    string
	// ClientID and Auth are the exchange's own client; without them it is the pool's ClientCredentials.
	ClientID string
	Auth     *ClientAuth

	SubjectTokenType string            // an access token's when empty
	Params           map[string]string // further form fields of an identity provider's own variant
	MaxEntries       int               // tokens kept in memory; 1024 when zero
}

func (e *Exchange) build(principal Principal, idp *aclauth.IdP) (*aclauth.Exchanger, error) {
	clientID, auth := e.ClientID, e.Auth
	if auth == nil {
		auth = principal.auth
		if clientID == "" {
			clientID = principal.clientID
		}
	}
	if auth == nil {
		return nil, errors.New("aclpool: the pool's principal is no client of the identity provider: " +
			"the exchange needs a ClientID and an Auth of its own")
	}
	return aclauth.NewExchanger(aclauth.ExchangeConfig{IdP: idp, ClientID: clientID, Auth: *auth, Audience: e.Audience,
		Scope: e.Scope, SubjectTokenType: e.SubjectTokenType, Params: e.Params, MaxEntries: e.MaxEntries})
}

type acquire struct {
	user   aclauth.TokenSource
	acting bool
}

// AcquireOption says for whom a lease is.
type AcquireOption func(*acquire)

// ActAs binds the lease to the user whose token this is: every call it makes is decided as the user's.
func ActAs(token string) AcquireOption {
	return ActAsSource(aclauth.TokenFunc(func(context.Context) (string, error) { return token, nil }))
}

// ActAsSource is ActAs with a source asked before each call, for a lease that outlives a token.
func ActAsSource(source aclauth.TokenSource) AcquireOption {
	return func(a *acquire) { a.user, a.acting = source, true }
}
