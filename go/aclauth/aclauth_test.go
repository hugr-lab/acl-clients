package aclauth

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/hugr-lab/acl-clients/go/internal/fakenode"
)

func doorOf(n *fakenode.Node) Door { return Door{URI: n.URI, CAFile: n.CAFile} }

func idpOf(t *testing.T, n *fakenode.Node, issuer string) *IdP {
	t.Helper()
	p, err := NewIdP(doorOf(n), issuer)
	if err != nil {
		t.Fatal(err)
	}
	return p
}

func write(t *testing.T, path, value string) {
	t.Helper()
	if err := os.WriteFile(path, []byte(value+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
}

func noSecret(t *testing.T, err error, secrets ...string) {
	t.Helper()
	for _, secret := range secrets {
		if strings.Contains(fmt.Sprintf("%v %+v %#v", err, err, err), secret) {
			t.Errorf("the error carries a secret: %v", err)
		}
	}
}

// answers issues a numbered token of the lifetime for every grant
func answers(lifetime time.Duration) func(url.Values) (int, map[string]any) {
	made := 0
	return func(url.Values) (int, map[string]any) {
		made++
		return 200, map[string]any{"access_token": fakenode.JWT("idp", "svc", fmt.Sprint(made), lifetime),
			"expires_in": int(lifetime.Seconds())}
	}
}

func TestTheOnlyIdPIsTaken(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, answers(time.Hour))
	// a cluster's own issuer signs tokens and signs nobody in: it is no choice
	node.Trust(map[string]any{"name": "cluster", "issuer": "https://kubernetes.default.svc", "clients": []any{}},
		idp.Issuer("corp"))
	source := ClientCredentials(idpOf(t, node, ""), "mcp", Secret(Func("test", func(context.Context) (string, error) { return "s3cret", nil })), "")
	bearer, err := source.Token(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if claims, ok := ParseClaims(bearer); !ok || claims.Subject != "svc" {
		t.Errorf("claims %+v", claims)
	}
	form := idp.Forms()[0]
	if form.Get("client_id") != "mcp" || form.Get("client_secret") != "s3cret" || form.Get("grant_type") != "client_credentials" {
		t.Errorf("form %v", form)
	}
}

func TestSeveralIdPsAreNamed(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	a, b := fakenode.StartIdP(t, answers(time.Hour)), fakenode.StartIdP(t, answers(time.Hour))
	// b's endpoints could not be read by the node just now; its clients say it signs people in - never silently a's turn
	down := map[string]any{"name": "partner", "issuer": b.URL, "clients": []any{map[string]any{"name": "x", "client_id": "x"}}}
	node.Trust(a.Issuer("corp"), down)
	_, err := idpOf(t, node, "").Issuer(t.Context())
	var choice *NotChosenError
	if !errors.Is(err, ErrIdPNotChosen) || !errors.As(err, &choice) || len(choice.Offered) != 2 {
		t.Fatalf("error %v", err)
	}
	if !strings.Contains(err.Error(), "corp") || !strings.Contains(err.Error(), "partner") {
		t.Errorf("the issuers are not named: %v", err)
	}
	for _, name := range []string{"CORP", a.URL, a.URL + "/"} {
		if issuer, err := idpOf(t, node, name).Issuer(t.Context()); err != nil || issuer.Name != "corp" {
			t.Errorf("%s: %+v %v", name, issuer, err)
		}
	}
	if issuer, err := idpOf(t, node, "partner").Issuer(t.Context()); err != nil || issuer.TokenEndpoint != b.URL+"/token" {
		t.Errorf("the issuer's own discovery was not read: %+v %v", issuer, err)
	}
	if _, err := idpOf(t, node, "other").Issuer(t.Context()); err == nil || !strings.Contains(err.Error(), "corp") {
		t.Errorf("an unknown issuer: %v", err)
	}
	node.Trust()
	if _, err := idpOf(t, node, "").Issuer(t.Context()); !errors.Is(err, ErrIdPNotChosen) {
		t.Errorf("no issuer: %v", err)
	}
}

func TestWorkloadFileIsReadAgain(t *testing.T) {
	t.Parallel()
	path := filepath.Join(t.TempDir(), "token")
	first, second := fakenode.JWT("cluster", "sa", "1", 10*time.Minute), fakenode.JWT("cluster", "sa", "2", 10*time.Minute)
	write(t, path, first)
	source := Workload(File(path))
	source.kept = 50 * time.Millisecond
	if got, err := source.Token(t.Context()); err != nil || got != first {
		t.Fatalf("%v", err)
	}
	write(t, path, second)
	time.Sleep(60 * time.Millisecond)
	if got, err := source.Token(t.Context()); err != nil || got != second {
		t.Fatalf("the replaced file was not read: %v", err)
	}
	// the file gone for a moment: the token still works
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	time.Sleep(60 * time.Millisecond)
	if got, err := source.Token(t.Context()); err != nil || got != second {
		t.Fatalf("a working token was dropped: %v", err)
	}
	write(t, path, fakenode.JWT("cluster", "sa", "3", -time.Minute))
	_, err := Workload(File(path)).Token(t.Context())
	if !errors.Is(err, ErrTokenExpired) || !strings.Contains(err.Error(), path) {
		t.Errorf("an expired file: %v", err)
	}
}

func TestAssertionInsteadOfASecret(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, answers(time.Hour))
	node.Trust(idp.Issuer("corp"))
	path := filepath.Join(t.TempDir(), "token")
	write(t, path, "the.workload.jwt")
	if _, err := ClientCredentials(idpOf(t, node, ""), "mcp", Assertion(File(path)), "").Token(t.Context()); err != nil {
		t.Fatal(err)
	}
	form := idp.Forms()[0]
	if form.Get("client_assertion") != "the.workload.jwt" || form.Get("client_assertion_type") != jwtBearer || form.Has("client_secret") {
		t.Errorf("form %v", form)
	}
}

func TestRenewedAheadAndOnce(t *testing.T) {
	t.Parallel()
	var asked atomic.Int32
	gate := make(chan struct{})
	source := newRenewing(0, func(context.Context, Tokens, bool) (Tokens, error) {
		n := asked.Add(1)
		if n == 2 {
			<-gate
		}
		life := time.Hour
		if n == 1 {
			life = 2 * time.Second // a fifth of it: renewed from 1.6 s on
		}
		now := time.Now()
		return Tokens{Bearer: fmt.Sprint("t", n), Expiry: now.Add(life), obtained: now}, nil
	})
	var wait sync.WaitGroup
	for range 20 {
		wait.Go(func() {
			if got, err := source.Token(t.Context()); err != nil || got != "t1" {
				t.Errorf("%s %v", got, err)
			}
		})
	}
	wait.Wait()
	time.Sleep(1700 * time.Millisecond)
	renewed := make(chan string, 1)
	go func() { got, _ := source.Token(context.Background()); renewed <- got }()
	for asked.Load() < 2 {
		time.Sleep(time.Millisecond)
	}
	if got, err := source.Token(t.Context()); err != nil || got != "t1" {
		t.Errorf("a call waited for a renewal while its token worked: %s %v", got, err)
	}
	close(gate)
	if got := <-renewed; got != "t2" || asked.Load() != 2 {
		t.Errorf("%s after %d", got, asked.Load())
	}
}

func TestRefusalsAreTypedAndSilent(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, func(form url.Values) (int, map[string]any) {
		return 401, map[string]any{"error": "invalid_client", "error_description": "bad " + form.Get("client_secret")}
	})
	node.Trust(idp.Issuer("corp"))
	node.User("pool", "native-pass", nil)
	secret := Func("test", func(context.Context) (string, error) { return "s3cret", nil })
	_, err := ClientCredentials(idpOf(t, node, ""), "mcp", Secret(secret), "").Token(t.Context())
	if !errors.Is(err, ErrRefused) || !strings.Contains(err.Error(), "invalid_client") {
		t.Errorf("%v", err)
	}
	noSecret(t, err, "s3cret")
	_, err = NativeUser(doorOf(node), "pool", secret).Token(t.Context())
	if !errors.Is(err, ErrRefused) {
		t.Errorf("%v", err)
	}
	noSecret(t, err, "s3cret")
	_, err = Password(Door{URI: "grpc+tcp://127.0.0.1:1"}, PasswordConfig{User: "u", Password: secret}).Token(t.Context())
	if err == nil || !strings.Contains(err.Error(), "TLS") {
		t.Errorf("a password over cleartext: %v", err)
	}
	exchanger, err := NewExchanger(ExchangeConfig{IdP: idpOf(t, node, ""), ClientID: "mcp", Auth: Secret(secret), Audience: "hugr"})
	if err != nil {
		t.Fatal(err)
	}
	user := fakenode.JWT("idp", "ann", "", time.Hour)
	_, err = exchanger.Exchange(t.Context(), user)
	if !errors.Is(err, ErrExchangeRefused) || errors.Is(err, ErrRefused) {
		t.Errorf("%v", err)
	}
	noSecret(t, err, "s3cret", user)
}

func TestNativeUserSignsInAgain(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	tickets := 0
	node.User("pool", "native-pass", func(user string) string {
		tickets++
		if tickets == 1 {
			return fakenode.Ticket(user, 2*time.Second)
		}
		return fakenode.Ticket(user, time.Hour)
	})
	path := filepath.Join(t.TempDir(), "password")
	write(t, path, "native-pass")
	source := NativeUser(doorOf(node), "pool", File(path))
	first, err := source.Token(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if claims, _ := ParseClaims(first); claims.Issuer != LocalIssuer || claims.Subject != "pool" {
		t.Errorf("claims %+v", claims)
	}
	if call := node.Calls()[0]; call.Header.Get("x-acl-sign-in")[0] != "native" {
		t.Errorf("headers %v", call.Header)
	}
	time.Sleep(2100 * time.Millisecond)
	second, err := source.Token(t.Context())
	if err != nil || second == first {
		t.Errorf("the ticket was not renewed: %v", err)
	}
}

func TestExchangeOncePerToken(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, answers(time.Hour))
	node.Trust(idp.Issuer("corp"))
	exchanger, err := NewExchanger(ExchangeConfig{IdP: idpOf(t, node, ""), ClientID: "mcp", Audience: "hugr", MaxEntries: 2,
		Auth: Secret(Func("test", func(context.Context) (string, error) { return "x", nil })), Params: map[string]string{"extra": "1"}})
	if err != nil {
		t.Fatal(err)
	}
	ann := fakenode.JWT("idp", "ann", "", time.Hour)
	var wait sync.WaitGroup
	for range 10 {
		wait.Go(func() {
			if _, err := exchanger.Exchange(t.Context(), ann); err != nil {
				t.Error(err)
			}
		})
	}
	wait.Wait()
	if made, served := exchanger.Stats(); made != 1 || served != 9 {
		t.Errorf("made %d, served %d", made, served)
	}
	form := idp.Forms()[0]
	if form.Get("subject_token") != ann || form.Get("audience") != "hugr" || form.Get("extra") != "1" {
		t.Errorf("form %v", form)
	}
	// a user's token about to end takes what it was exchanged for with it
	brief := fakenode.JWT("idp", "bob", "", 2*time.Second)
	if _, err := exchanger.Exchange(t.Context(), brief); err != nil {
		t.Fatal(err)
	}
	time.Sleep(2100 * time.Millisecond)
	if _, err := exchanger.Exchange(t.Context(), brief); !errors.Is(err, ErrTokenExpired) {
		t.Errorf("an expired user's token: %v", err)
	}
	for i := range 5 {
		if _, err := exchanger.Exchange(t.Context(), fakenode.JWT("idp", "u", fmt.Sprint(i), time.Hour)); err != nil {
			t.Fatal(err)
		}
	}
	if len(exchanger.entries) != 2 || exchanger.recent.Len() != 2 {
		t.Errorf("%d entries kept", len(exchanger.entries))
	}
}

func TestDeviceAndRefresh(t *testing.T) {
	t.Parallel()
	slowDownStep = 0
	node := fakenode.Start(t)
	polls, refreshes := 0, 0
	idp := fakenode.StartIdP(t, func(form url.Values) (int, map[string]any) {
		switch {
		case form.Get("_path") == "/device":
			return 200, map[string]any{"device_code": "dc", "user_code": "ABCD", "verification_uri": "http://idp/device", "interval": 1}
		case form.Get("grant_type") == "refresh_token":
			refreshes++
			if refreshes > 1 {
				return 400, map[string]any{"error": "invalid_grant"}
			}
			return 200, map[string]any{"access_token": fakenode.JWT("idp", "ann", "r", 2*time.Second)}
		}
		polls++
		if polls == 1 {
			return 400, map[string]any{"error": "authorization_pending"}
		}
		return 200, map[string]any{"access_token": fakenode.JWT("idp", "ann", "d", 2*time.Second), "refresh_token": "rt"}
	})
	node.Trust(idp.Issuer("corp", map[string]any{"name": "desktop", "client_id": "acl-desktop", "flows": []string{"device"}},
		map[string]any{"name": "web", "client_id": "web", "flows": []string{"authcode"}}))
	shown := ""
	source := Device(PersonConfig{IdP: idpOf(t, node, ""), Prompt: Prompt{ShowCode: func(code, _, _ string) { shown = code }}})
	if _, err := source.Token(t.Context()); !errors.Is(err, ErrSignInAgain) || shown != "" {
		t.Fatalf("a call asked a person: %v", err)
	}
	if err := source.SignIn(t.Context()); err != nil || shown != "ABCD" {
		t.Fatalf("%q %v", shown, err)
	}
	if form := idp.Forms()[0]; form.Get("client_id") != "acl-desktop" {
		t.Errorf("form %v", form)
	}
	time.Sleep(2100 * time.Millisecond)
	if _, err := source.Token(t.Context()); err != nil || refreshes != 1 {
		t.Fatalf("not refreshed: %v", err)
	}
	time.Sleep(2100 * time.Millisecond)
	if _, err := source.Token(t.Context()); !errors.Is(err, ErrSignInAgain) {
		t.Errorf("the refresh refused: %v", err)
	}
}

func TestBrowser(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, answers(time.Hour))
	node.Trust(idp.Issuer("corp", map[string]any{"name": "desktop", "client_id": "acl-desktop", "flows": []string{"authcode"}}))
	asked := make(chan url.Values, 1)
	open := func(address string) error {
		u, _ := url.Parse(address)
		q := u.Query()
		asked <- q
		go func() {
			for _, state := range []string{"forged", q.Get("state")} {
				response, err := http.Get(q.Get("redirect_uri") + "?code=" + state + "-code&state=" + state)
				if err != nil {
					t.Error(err)
					return
				}
				response.Body.Close()
				if (state == "forged") != (response.StatusCode == http.StatusBadRequest) {
					t.Errorf("state %s: HTTP %d", state, response.StatusCode)
				}
			}
		}()
		return nil
	}
	if err := Browser(PersonConfig{IdP: idpOf(t, node, ""), Prompt: Prompt{OpenBrowser: open}}).SignIn(t.Context()); err != nil {
		t.Fatal(err)
	}
	q, form := <-asked, idp.Forms()[0]
	if form.Get("code") != q.Get("state")+"-code" || challenge(form.Get("code_verifier")) != q.Get("code_challenge") {
		t.Errorf("form %v", form)
	}
}

func TestMetadataEndpoints(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		q := r.URL.Query()
		switch {
		case r.Header.Get("Metadata-Flavor") == "Google" && q.Get("audience") == "hugr":
			fmt.Fprint(w, "gcp-token")
		case r.Header.Get("X-IDENTITY-HEADER") == "h" && q.Get("resource") == "api://hugr" && q.Get("client_id") == "c":
			fmt.Fprint(w, `{"access_token":"azure-token","expires_in":"3599"}`)
		default:
			w.WriteHeader(400)
		}
	}))
	defer server.Close()
	t.Setenv("GCE_METADATA_HOST", strings.TrimPrefix(server.URL, "http://"))
	t.Setenv("IDENTITY_ENDPOINT", server.URL)
	t.Setenv("IDENTITY_HEADER", "h")
	if got, err := GCP("hugr").Read(t.Context()); err != nil || got != "gcp-token" {
		t.Errorf("%s %v", got, err)
	}
	if got, err := Azure("api://hugr", "c").Read(t.Context()); err != nil || got != "azure-token" {
		t.Errorf("%s %v", got, err)
	}
	if _, err := GCP("").Read(t.Context()); err == nil {
		t.Error("no audience")
	}
}

func TestTokensDoNotPrint(t *testing.T) {
	t.Parallel()
	tokens := Tokens{Bearer: "secret-bearer", refresh: "secret-refresh"}
	noSecret(t, fmt.Errorf("%v %+v %#v", tokens, tokens, tokens), "secret-bearer", "secret-refresh")
}
