package aclauth

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"errors"
	"fmt"
	"html"
	"net"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"time"
)

// Prompt shows a person how to sign in.
type Prompt struct {
	// OpenBrowser opens the identity provider's page; the system's browser when nil.
	OpenBrowser func(url string) error
	// ShowCode shows a device code; written to stderr when nil.
	ShowCode func(userCode, verificationURI, completeURI string)
}

// PersonConfig is a person's sign-in at the identity provider with a public client.
type PersonConfig struct {
	IdP      *IdP
	ClientID string        // empty: the one client the door lists for the flow
	Client   string        // or that client by the door's name for it
	Scope    string        // "openid" when empty
	Port     int           // the loopback redirect's; any free one when 0
	Timeout  time.Duration // how long the person has; 5 minutes when 0
	Prompt   Prompt
}

var slowDownStep = 5 * time.Second // RFC 8628 §3.5; tests shorten it

// Browser signs a person in by the authorization code with PKCE and a loopback redirect (RFC 8252).
func Browser(config PersonConfig) *Renewing { return person(config, "authcode", browser) }

// Device signs a person in by a code entered elsewhere (RFC 8628).
func Device(config PersonConfig) *Renewing { return person(config, "device", device) }

type personFlow func(ctx context.Context, config PersonConfig, issuer Issuer, clientID string) (Tokens, error)

func person(config PersonConfig, flow string, run personFlow) *Renewing {
	if config.Scope == "" {
		config.Scope = "openid"
	}
	if config.Timeout <= 0 {
		config.Timeout = 5 * time.Minute
	}
	return newRenewing(0, func(ctx context.Context, previous Tokens, interactive bool) (Tokens, error) {
		issuer, err := config.IdP.Issuer(ctx)
		if err != nil {
			return Tokens{}, err
		}
		clientID, err := chooseClient(config, issuer, flow)
		if err != nil {
			return Tokens{}, err
		}
		if previous.refresh != "" {
			fresh, err := config.IdP.grant(ctx, url.Values{"grant_type": {"refresh_token"}, "client_id": {clientID},
				"refresh_token": {previous.refresh}}, "the token refresh", ErrRefused)
			if err == nil {
				if fresh.refresh == "" {
					fresh.refresh = previous.refresh
				}
				return fresh, nil
			}
			if !errors.Is(err, ErrRefused) {
				return Tokens{}, err // not an answer: the refresh token may still be good
			}
		}
		if !interactive {
			return Tokens{}, fmt.Errorf("%w: the session at %s has ended", ErrSignInAgain, issuer.URL)
		}
		ctx, cancel := context.WithTimeout(ctx, config.Timeout)
		defer cancel()
		return run(ctx, config, issuer, clientID)
	})
}

func chooseClient(config PersonConfig, issuer Issuer, flow string) (string, error) {
	if config.ClientID != "" {
		return config.ClientID, nil
	}
	var found []DoorClient
	for _, client := range issuer.Clients {
		if config.Client != "" && strings.EqualFold(client.Name, config.Client) {
			return client.ClientID, nil
		}
		if config.Client == "" && client.ClientID != "" && client.runs(flow) {
			found = append(found, client)
		}
	}
	if len(found) == 1 {
		return found[0].ClientID, nil
	}
	e := &NotChosenError{What: "client", detail: " by the flow " + flow + " at " + issuer.URL}
	for _, client := range found {
		e.Offered = append(e.Offered, client.Name)
	}
	return "", e
}

func randomText(bytes int) string {
	data := make([]byte, bytes)
	_, _ = rand.Read(data) // never fails (crypto/rand)
	return base64.RawURLEncoding.EncodeToString(data)
}

func challenge(verifier string) string {
	sum := sha256.Sum256([]byte(verifier))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func device(ctx context.Context, config PersonConfig, issuer Issuer, clientID string) (Tokens, error) {
	const what = "the device sign-in"
	if issuer.DeviceEndpoint == "" {
		return Tokens{}, fmt.Errorf("the issuer %s offers no device sign-in", issuer.URL)
	}
	// PKCE here too: an identity provider whose client demands it refuses the request without
	verifier := randomText(32)
	start, err := config.IdP.post(ctx, issuer.DeviceEndpoint, url.Values{"client_id": {clientID}, "scope": {config.Scope},
		"code_challenge": {challenge(verifier)}, "code_challenge_method": {"S256"}}, what, ErrRefused)
	if err != nil {
		return Tokens{}, err
	}
	if start.DeviceCode == "" {
		return Tokens{}, fmt.Errorf("%s: the identity provider answered no device code", what)
	}
	if start.ExpiresIn > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, time.Duration(start.ExpiresIn)*time.Second)
		defer cancel()
	}
	show := config.Prompt.ShowCode
	if show == nil {
		show = func(code, uri, complete string) {
			if complete != "" {
				fmt.Fprintf(os.Stderr, "Sign in: open %s (code %s)\n", complete, code)
			} else {
				fmt.Fprintf(os.Stderr, "Sign in: open %s and enter the code %s\n", uri, code)
			}
		}
	}
	show(start.UserCode, start.VerificationURI, start.CompleteURI)
	interval := 5 * time.Second
	if start.Interval > 0 {
		interval = time.Duration(start.Interval) * time.Second
	}
	poll := url.Values{"grant_type": {grantDevice}, "client_id": {clientID}, "device_code": {start.DeviceCode},
		"code_verifier": {verifier}}
	for {
		select {
		case <-ctx.Done():
			return Tokens{}, fmt.Errorf("%s was not completed: %w", what, ctx.Err())
		case <-time.After(interval):
		}
		out, err := config.IdP.post(ctx, issuer.TokenEndpoint, poll, what, ErrRefused)
		if err == nil {
			return out.tokens(what)
		}
		var refusal *IdPError
		if !errors.As(err, &refusal) {
			return Tokens{}, err
		}
		switch refusal.Code {
		case "authorization_pending":
		case "slow_down":
			interval += slowDownStep
		default:
			return Tokens{}, err
		}
	}
}

func browser(ctx context.Context, config PersonConfig, issuer Issuer, clientID string) (Tokens, error) {
	const what = "the browser sign-in"
	if issuer.AuthorizationEndpoint == "" {
		return Tokens{}, fmt.Errorf("the issuer %s offers no browser sign-in", issuer.URL)
	}
	authorize, err := url.Parse(issuer.AuthorizationEndpoint)
	if err != nil || (authorize.Scheme != "https" && authorize.Scheme != "http") {
		return Tokens{}, fmt.Errorf("the issuer %s answered no usable authorization endpoint", issuer.URL)
	}
	listener, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", config.Port))
	if err != nil {
		return Tokens{}, fmt.Errorf("%s: no loopback address for its redirect: %w", what, err)
	}
	verifier, state := randomText(32), randomText(16)
	answers := make(chan url.Values, 1)
	mux := http.NewServeMux()
	mux.HandleFunc("GET /callback", func(w http.ResponseWriter, r *http.Request) {
		query := r.URL.Query()
		text, code := "Signed in. You can close this window.", http.StatusOK
		switch {
		case subtle.ConstantTimeCompare([]byte(query.Get("state")), []byte(state)) != 1:
			text, code = "This is not the sign-in that was started.", http.StatusBadRequest
		default:
			if refused := query.Get("error"); refused != "" {
				text = "Sign-in failed: " + refused
			}
			select {
			case answers <- query:
			default:
			}
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.WriteHeader(code)
		fmt.Fprintf(w, "<!doctype html><meta charset=\"utf-8\"><title>Sign-in</title><p>%s</p>", html.EscapeString(text))
	})
	server := &http.Server{Handler: mux, ReadHeaderTimeout: 10 * time.Second}
	go func() { _ = server.Serve(listener) }()
	defer func() {
		// the page is still being written when its answer arrives
		stop, cancel := context.WithTimeout(context.WithoutCancel(ctx), 2*time.Second)
		defer cancel()
		_ = server.Shutdown(stop)
	}()
	redirect := fmt.Sprintf("http://127.0.0.1:%d/callback", listener.Addr().(*net.TCPAddr).Port)
	query := authorize.Query()
	for key, value := range map[string]string{"response_type": "code", "client_id": clientID, "redirect_uri": redirect,
		"scope": config.Scope, "state": state, "code_challenge": challenge(verifier), "code_challenge_method": "S256"} {
		query.Set(key, value)
	}
	authorize.RawQuery = query.Encode()
	open := config.Prompt.OpenBrowser
	if open == nil {
		open = openBrowser
	}
	if err := open(authorize.String()); err != nil {
		return Tokens{}, fmt.Errorf("%s: no browser could be opened, use the device flow: %w", what, err)
	}
	select {
	case <-ctx.Done():
		return Tokens{}, fmt.Errorf("%s was not completed: %w", what, ctx.Err())
	case got := <-answers:
		if refused := got.Get("error"); refused != "" {
			return Tokens{}, &IdPError{What: what, Code: errorCode(refused), kind: ErrRefused}
		}
		return config.IdP.grant(ctx, url.Values{"grant_type": {"authorization_code"}, "client_id": {clientID},
			"code": {got.Get("code")}, "redirect_uri": {redirect}, "code_verifier": {verifier}}, what, ErrRefused)
	}
}

// CanOpenBrowser guesses whether a person sits at this machine's browser.
func CanOpenBrowser() bool {
	if os.Getenv("SSH_CONNECTION") != "" {
		return false
	}
	if runtime.GOOS == "linux" {
		if os.Getenv("DISPLAY") == "" && os.Getenv("WAYLAND_DISPLAY") == "" {
			return false
		}
		_, err := exec.LookPath("xdg-open")
		return err == nil
	}
	return runtime.GOOS == "darwin" || runtime.GOOS == "windows"
}

func openBrowser(address string) error {
	var command *exec.Cmd
	switch runtime.GOOS {
	case "darwin":
		command = exec.Command("open", address)
	case "windows":
		command = exec.Command("rundll32", "url.dll,FileProtocolHandler", address)
	default:
		command = exec.Command("xdg-open", address)
	}
	if err := command.Start(); err != nil {
		return err
	}
	go func() { _ = command.Wait() }()
	return nil
}
