package aclauth

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const (
	idpTimeout   = 30 * time.Second
	maxAnswer    = 1 << 20
	jwtBearer    = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
	grantExch    = "urn:ietf:params:oauth:grant-type:token-exchange"
	grantDevice  = "urn:ietf:params:oauth:grant-type:device_code"
	typeAccess   = "urn:ietf:params:oauth:token-type:access_token"
	formEncoding = "application/x-www-form-urlencoded"
)

// IdP is the identity provider to sign in at: the one named, or the only one the door offers. The door is asked once.
type IdP struct {
	door   Door
	named  string
	client *http.Client

	mu     sync.Mutex
	issuer *Issuer
}

// NewIdP names an issuer by the door's name for it or by its URL; empty takes the door's only one. The identity
// provider's certificate is checked against the system's roots and the door's CA file.
func NewIdP(door Door, issuer string) (*IdP, error) {
	if err := door.Validate(); err != nil {
		return nil, err
	}
	pem, err := door.CA()
	if err != nil {
		return nil, err
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	if pem != nil {
		roots, err := x509.SystemCertPool()
		if err != nil {
			roots = x509.NewCertPool()
		}
		roots.AppendCertsFromPEM(pem)
		transport.TLSClientConfig = &tls.Config{MinVersion: tls.VersionTLS12, RootCAs: roots}
	}
	return &IdP{door: door, named: issuer, client: noRedirects(transport, idpTimeout)}, nil
}

// noRedirects: a form with a credential goes to the endpoint it was meant for, never where an answer points.
func noRedirects(transport http.RoundTripper, timeout time.Duration) *http.Client {
	return &http.Client{Transport: transport, Timeout: timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
}

// Issuer answers the identity provider with its endpoints. An error is not kept: the next call asks again.
func (p *IdP) Issuer(ctx context.Context) (Issuer, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.issuer != nil {
		return *p.issuer, nil
	}
	issuer, err := p.choose(ctx)
	if err != nil {
		return Issuer{}, err
	}
	if issuer.TokenEndpoint == "" {
		if err := p.readEndpoints(ctx, &issuer); err != nil {
			return Issuer{}, err
		}
	}
	p.issuer = &issuer
	return issuer, nil
}

func (p *IdP) choose(ctx context.Context) (Issuer, error) {
	byURL := strings.Contains(p.named, "://")
	offered, err := p.door.Discover(ctx)
	if err != nil && !byURL {
		return Issuer{}, err
	}
	if p.named != "" {
		for _, issuer := range offered {
			if strings.EqualFold(issuer.Name, p.named) || bare(issuer.URL) == bare(p.named) {
				return issuer, nil
			}
		}
		if byURL && len(offered) == 0 {
			return Issuer{URL: p.named}, nil // the door did not say: the issuer's own discovery does
		}
		return Issuer{}, fmt.Errorf("the node does not trust the issuer %s; it trusts %s", p.named, names(offered))
	}
	var candidates []Issuer
	for _, issuer := range offered {
		if issuer.signsIn() {
			candidates = append(candidates, issuer)
		}
	}
	if len(candidates) != 1 {
		e := &NotChosenError{What: "identity provider"}
		for _, issuer := range candidates {
			e.Offered = append(e.Offered, issuer.String())
		}
		return Issuer{}, e
	}
	return candidates[0], nil
}

func names(issuers []Issuer) string {
	out := make([]string, len(issuers))
	for i, issuer := range issuers {
		out[i] = issuer.String()
	}
	if len(out) == 0 {
		return "none"
	}
	return strings.Join(out, ", ")
}

func bare(u string) string { return strings.TrimSuffix(u, "/") }

func (p *IdP) readEndpoints(ctx context.Context, issuer *Issuer) error {
	location := bare(issuer.URL) + "/.well-known/openid-configuration"
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, location, nil)
	if err != nil {
		return err
	}
	status, body, err := do(p.client, request)
	if err != nil {
		return fmt.Errorf("could not read the endpoints of %s: %w", issuer.URL, err)
	}
	var document Issuer
	if status != http.StatusOK || json.Unmarshal(body, &document) != nil || document.TokenEndpoint == "" {
		return fmt.Errorf("the issuer %s answered no token endpoint (HTTP %d)", issuer.URL, status)
	}
	issuer.TokenEndpoint = document.TokenEndpoint
	if issuer.DeviceEndpoint == "" {
		issuer.DeviceEndpoint = document.DeviceEndpoint
	}
	if issuer.AuthorizationEndpoint == "" {
		issuer.AuthorizationEndpoint = document.AuthorizationEndpoint
	}
	return nil
}

// do answers a request's status and body.
func do(client *http.Client, request *http.Request) (int, []byte, error) {
	response, err := client.Do(request)
	if err != nil {
		return 0, nil, err
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, maxAnswer))
	return response.StatusCode, body, err
}

type answer struct {
	AccessToken  string `json:"access_token"`
	RefreshToken string `json:"refresh_token"`
	ExpiresIn    number `json:"expires_in"`
	Error        string `json:"error"`

	DeviceCode      string `json:"device_code"`
	UserCode        string `json:"user_code"`
	VerificationURI string `json:"verification_uri"`
	CompleteURI     string `json:"verification_uri_complete"`
	Interval        number `json:"interval"`
}

// number takes 300 and "300": Azure's endpoints answer the second.
type number int64

func (n *number) UnmarshalJSON(data []byte) error {
	var value json.Number
	if err := json.Unmarshal([]byte(strings.Trim(string(data), `"`)), &value); err != nil {
		return nil // an unreadable number is an unknown one
	}
	f, _ := value.Float64()
	*n = number(f)
	return nil
}

// post sends a form; what names the request in errors, kind is the error's class.
func (p *IdP) post(ctx context.Context, endpoint string, form url.Values, what string, kind error) (*answer, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, strings.NewReader(form.Encode()))
	if err != nil {
		return nil, err
	}
	request.Header.Set("Content-Type", formEncoding)
	request.Header.Set("Accept", "application/json")
	status, body, err := do(p.client, request)
	if err != nil {
		return nil, fmt.Errorf("%s: %w", what, err)
	}
	var out answer
	parsed := json.Unmarshal(body, &out) == nil
	if status != http.StatusOK {
		if status >= 500 && out.Error == "" {
			return nil, fmt.Errorf("%s: the identity provider answered HTTP %d", what, status)
		}
		return nil, &IdPError{What: what, Code: errorCode(out.Error), Status: status, kind: kind}
	}
	if !parsed {
		return nil, fmt.Errorf("%s: the identity provider's answer is not JSON", what)
	}
	return &out, nil
}

// errorCode keeps what RFC 6749 calls a code: a short word, never a sentence that may quote the request.
func errorCode(code string) string {
	if len(code) > 64 {
		return ""
	}
	for _, r := range code {
		if !(r == '_' || r == '-' || r == '.' || r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9') {
			return ""
		}
	}
	return code
}

func (p *IdP) grant(ctx context.Context, form url.Values, what string, kind error) (Tokens, error) {
	issuer, err := p.Issuer(ctx)
	if err != nil {
		return Tokens{}, err
	}
	out, err := p.post(ctx, issuer.TokenEndpoint, form, what, kind)
	if err != nil {
		return Tokens{}, err
	}
	return out.tokens(what)
}

func (a *answer) tokens(what string) (Tokens, error) {
	if a.AccessToken == "" {
		return Tokens{}, fmt.Errorf("%s: the identity provider answered no access token", what)
	}
	t := newTokens(a.AccessToken)
	if a.ExpiresIn > 0 {
		t.Expiry = t.obtained.Add(time.Duration(a.ExpiresIn) * time.Second)
	}
	t.refresh = a.RefreshToken
	return t, nil
}

// ClientAuth proves a client to its identity provider.
type ClientAuth struct {
	source    Source
	assertion bool
}

// Secret proves the client by its secret.
func Secret(source Source) ClientAuth { return ClientAuth{source: source} }

// Assertion proves the client by a signed JWT (RFC 7523) - the workload's identity, so no secret exists.
func Assertion(source Source) ClientAuth { return ClientAuth{source: source, assertion: true} }

func (a ClientAuth) apply(ctx context.Context, form url.Values) error {
	if a.source == nil {
		return errNoSource
	}
	value, err := a.source.Read(ctx)
	if err != nil {
		return fmt.Errorf("the client's credential: %w", err)
	}
	if a.assertion {
		form.Set("client_assertion_type", jwtBearer)
		form.Set("client_assertion", value)
	} else {
		form.Set("client_secret", value)
	}
	return nil
}

func setIf(form url.Values, key, value string) {
	if value != "" {
		form.Set(key, value)
	}
}
