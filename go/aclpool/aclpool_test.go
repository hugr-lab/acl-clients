package aclpool

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/apache/arrow-adbc/go/adbc"
	"github.com/apache/arrow-go/v18/arrow/array"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/hugr-lab/acl-clients/go/aclauth"
	"github.com/hugr-lab/acl-clients/go/internal/fakenode"
)

func file(t *testing.T, value string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "secret")
	if err := os.WriteFile(path, []byte(value), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func jwt(subject string) string { return fakenode.JWT("idp", subject, "", time.Hour) }

func start(t *testing.T, node *fakenode.Node, change func(*Config)) *Pool {
	t.Helper()
	config := Config{URI: node.URI, CAFile: node.CAFile, MaxConns: 3,
		Principal: Workload(TokenFile(file(t, fakenode.JWT("cluster", "pool", "", time.Hour))))}
	if change != nil {
		change(&config)
	}
	p, err := New(t.Context(), config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(p.Close)
	return p
}

func lease(t *testing.T, p *Pool, options ...AcquireOption) *Conn {
	t.Helper()
	c, err := p.Acquire(t.Context(), options...)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(c.Release)
	return c
}

type querier interface {
	Query(ctx context.Context, sql string, args ...any) (array.RecordReader, error)
}

func who(t *testing.T, c querier, args ...any) string {
	t.Helper()
	rows, err := c.Query(t.Context(), "SELECT who", args...)
	if err != nil {
		t.Error(err)
		return ""
	}
	defer rows.Release()
	return read(t, rows)
}

func read(t *testing.T, rows array.RecordReader) string {
	t.Helper()
	out := ""
	for rows.Next() {
		out = rows.RecordBatch().Column(0).(*array.String).Value(0)
	}
	if err := rows.Err(); err != nil {
		t.Error(err)
	}
	return out
}

func TestLeaseIsItsUsers(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, nil)
	ann, bob := jwt("ann"), jwt("bob")
	node.Reset()
	for _, user := range []string{ann, bob, ann} {
		c := lease(t, p, ActAs(user))
		if got := who(t, c); got != user {
			t.Errorf("ran as %s", got)
		}
		if got := who(t, c, "north", 7, nil, 1.5, true, []byte("x"), time.Now()); got != user {
			t.Errorf("a bound statement ran as %s", got)
		}
		if n, err := c.Exec(t.Context(), "UPDATE x"); err != nil || n != 1 {
			t.Errorf("%d %v", n, err)
		}
		c.Release()
	}
	for _, call := range node.Calls() {
		if got := call.ActAs(); len(got) != 1 {
			t.Errorf("%s carried %d users", call.Method, len(got))
		}
	}
	node.Reset()
	own := lease(t, p)
	if claims, _ := aclauth.ParseClaims(who(t, own)); claims.Subject != "pool" {
		t.Errorf("the pool's own lease ran as %s", claims.Subject)
	}
	for _, call := range node.Calls() {
		if len(call.ActAs()) != 0 {
			t.Errorf("%s of the pool's own lease carried a user", call.Method)
		}
	}
	if stat := p.Stat(); stat.Acquires != 4 || stat.ActingAcquires != 3 || stat.Total != 1 || stat.Leased != 1 {
		t.Errorf("%+v", stat)
	}
}

func TestReleaseClosesWhatIsOpenAsTheUser(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, nil)
	c := lease(t, p, ActAs(jwt("ann")))
	stmt, err := c.NewStatement()
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(stmt.SetSqlQuery("SELECT who"), stmt.Prepare(t.Context())); err != nil {
		t.Fatal(err)
	}
	if _, _, err := stmt.ExecuteQuery(t.Context()); err != nil { // never released by the caller
		t.Fatal(err)
	}
	node.Reset()
	c.Release()
	c.Release()
	closed := 0
	for _, call := range node.Calls() { // the abandoned stream's DoGet may still arrive
		if len(call.ActAs()) != 1 {
			t.Errorf("%s at the release was not the user's", call.Method)
		}
		if call.Method == "DoAction" {
			closed++
		}
	}
	if closed != 1 {
		t.Errorf("the prepared statement was closed %d times", closed)
	}
	if _, err := c.Query(t.Context(), "SELECT 1"); !errors.Is(err, ErrReleased) {
		t.Errorf("a released lease: %v", err)
	}
	if stat := p.Stat(); stat.Idle != 1 || stat.Leased != 0 {
		t.Errorf("%+v", stat)
	}
	p.Close()
	if open, _ := node.Sessions(); open != 0 {
		t.Errorf("%d sessions left on the node", open)
	}
}

func TestALeaseForAUserKeepsTheSession(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, nil)
	c := lease(t, p, ActAs(jwt("ann")))
	for _, key := range []string{adbc.OptionKeyAutoCommit, adbc.OptionKeyCurrentDbSchema} {
		if err := c.SetSessionOption(key, "false"); !errors.Is(err, ErrSessionState) {
			t.Errorf("%s: %v", key, err)
		}
	}
	c.Release()
	own := lease(t, p)
	if err := own.SetSessionOption(adbc.OptionKeyAutoCommit, adbc.OptionValueDisabled); err != nil {
		t.Fatal(err)
	}
	own.Release()
	if got := who(t, lease(t, p, ActAs(jwt("ann")))); got != jwt("ann") {
		t.Errorf("ran as %s", got)
	}
	if _, opened := node.Sessions(); opened != 2 {
		t.Errorf("a session in a transaction was handed on (%d opened)", opened)
	}
}

func TestAffinity(t *testing.T) {
	t.Parallel()
	for _, off := range []bool{false, true} {
		node := fakenode.Start(t)
		p := start(t, node, func(c *Config) { c.NoAffinity = off })
		names := []string{"ann", "bob", "eve"}
		var leases []*Conn
		for _, name := range names {
			leases = append(leases, lease(t, p, ActAs(jwt(name))))
		}
		for _, c := range leases {
			who(t, c)
			c.Release()
		}
		node.Reset()
		sessions := map[string]map[string]bool{}
		for range 3 {
			for _, name := range []string{"eve", "ann", "ann", "bob"} {
				rows, err := p.Query(t.Context(), ActAs(jwt(name)), "SELECT who")
				if err != nil {
					t.Fatal(err)
				}
				read(t, rows)
				rows.Release()
			}
		}
		for _, call := range node.Calls() {
			claims, _ := aclauth.ParseClaims(call.ActAs()[0])
			if sessions[claims.Subject] == nil {
				sessions[claims.Subject] = map[string]bool{}
			}
			sessions[claims.Subject][call.Session()] = true
		}
		spread := false
		for _, used := range sessions {
			spread = spread || len(used) > 1
		}
		if spread != off {
			t.Errorf("affinity off=%v: %v", off, sessions)
		}
		if hits := p.Stat().AffinityHits; (hits == 12) == off {
			t.Errorf("off=%v: %d hits", off, hits)
		}
	}
}

func TestAcquireWaits(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, func(c *Config) { c.MaxConns = 1 })
	held := lease(t, p)
	brief, cancel := context.WithTimeout(t.Context(), 50*time.Millisecond)
	defer cancel()
	if _, err := p.Acquire(brief); !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("%v", err)
	}
	time.AfterFunc(50*time.Millisecond, held.Release)
	c := lease(t, p, ActAs(jwt("ann")))
	if stat := p.Stat(); stat.WaitedAcquires != 1 || stat.WaitTime < 30*time.Millisecond || stat.Total != 1 {
		t.Errorf("%+v", stat)
	}
	waiting := make(chan error, 1)
	go func() { _, err := p.Acquire(context.Background()); waiting <- err }()
	time.Sleep(20 * time.Millisecond)
	p.Close()
	if err := <-waiting; !errors.Is(err, ErrClosed) {
		t.Errorf("a waiter of a closed pool: %v", err)
	}
	c.Release()
	if _, err := p.Acquire(t.Context()); !errors.Is(err, ErrClosed) {
		t.Errorf("%v", err)
	}
}

func TestManyUsersAtOnce(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, nil)
	var wait sync.WaitGroup
	for i := range 40 {
		wait.Go(func() {
			user := jwt(fmt.Sprint("u", i%7))
			c, err := p.Acquire(t.Context(), ActAs(user))
			if err != nil {
				t.Error(err)
				return
			}
			defer c.Release()
			for range 3 {
				if got := who(t, c); got != user {
					t.Errorf("%s ran as %s", user, got)
				}
			}
		})
	}
	wait.Wait()
	if _, opened := node.Sessions(); opened > 3 {
		t.Errorf("%d sessions under MaxConns 3", opened)
	}
}

func TestLostSessionIsReplaced(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, nil)
	a, b := lease(t, p), lease(t, p)
	b.Release()
	var down atomic.Bool
	down.Store(true)
	node.Fail(func(c fakenode.Call) error {
		if down.Load() && (c.Session() == "s1" || c.Session() == "s2") {
			return status.Error(codes.Unavailable, "acl: node is draining - not accepting new sessions")
		}
		return nil
	})
	_, err := a.Query(t.Context(), "SELECT who")
	if !errors.Is(err, ErrSessionLost) || !errors.Is(err, ErrDraining) {
		t.Fatalf("%v", err)
	}
	a.Release()
	// the other idle session died with it: it is asked before it is handed out, and no caller sees that
	if got := who(t, lease(t, p, ActAs(jwt("ann")))); got != jwt("ann") {
		t.Errorf("ran as %s", got)
	}
	if stat := p.Stat(); stat.Replaced != 2 || stat.Total != 1 {
		t.Errorf("%+v", stat)
	}
	down.Store(false)
}

func TestErrorsAreTyped(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, nil)
	var answer atomic.Value
	answer.Store("")
	node.Fail(func(c fakenode.Call) error {
		if text := answer.Load().(string); text != "" && len(c.ActAs()) > 0 {
			return status.Error(codes.PermissionDenied, text)
		}
		return nil
	})
	ann := jwt("ann")
	for text, kind := range map[string]error{
		"acl: act_as: the user's token is refused":                                            ErrUserToken,
		"acl: act_as: none of the roles is the pool":                                          ErrActAs,
		"acl: no select on sales.orders":                                                      nil,
		"acl: Binder Error: acl: act_as - a statement run for a user is one statement: BEGIN": ErrSessionState,
	} {
		answer.Store(text)
		_, err := p.Query(t.Context(), ActAs(ann), "SELECT who")
		if err == nil || !strings.Contains(err.Error(), text) {
			t.Errorf("%s: the node's words are lost: %v", text, err)
		}
		for _, other := range []error{ErrUserToken, ErrActAs, ErrSessionLost, ErrSessionState} {
			if errors.Is(err, other) != (other == kind) {
				t.Errorf("%s: is %v: %v", text, other, errors.Is(err, other))
			}
		}
		if strings.Contains(fmt.Sprintf("%+v %#v", err, err), ann) {
			t.Error("the error carries the user's token")
		}
	}
	answer.Store("")
	node.Reset()
	if _, err := p.Acquire(t.Context(), ActAs(fakenode.JWT("idp", "ann", "", -time.Minute))); !errors.Is(err, ErrUserToken) {
		t.Errorf("%v", err)
	}
	if _, err := p.Acquire(t.Context(), ActAs("")); !errors.Is(err, ErrUserToken) {
		t.Errorf("%v", err)
	}
	if n := len(node.Calls()); n != 0 {
		t.Errorf("%d calls with a token known to be bad", n)
	}
	// a token that ends in the middle of a lease
	source := aclauth.TokenFunc(func() func(context.Context) (string, error) {
		n := 0
		return func(context.Context) (string, error) {
			if n++; n > 1 {
				return fakenode.JWT("idp", "ann", "", -time.Minute), nil
			}
			return ann, nil
		}
	}())
	if _, err := lease(t, p, ActAsSource(source)).Query(t.Context(), "SELECT who"); !errors.Is(err, ErrUserToken) {
		t.Errorf("%v", err)
	}
	if stat := p.Stat(); stat.Replaced != 0 {
		t.Errorf("a refusal cost a session: %+v", stat)
	}
}

func TestExchange(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, func(form url.Values) (int, map[string]any) {
		if claims, _ := aclauth.ParseClaims(form.Get("subject_token")); claims.Subject != "eve" {
			return 200, map[string]any{"access_token": fakenode.JWT("platform", claims.Subject, "", time.Hour)}
		}
		return 400, map[string]any{"error": "access_denied"}
	})
	node.Trust(idp.Issuer("corp"))
	auth := Assertion(TokenFile(file(t, "workload.jwt.token")))
	p := start(t, node, func(c *Config) { c.UserTokens = &Exchange{Audience: "hugr", ClientID: "mcp", Auth: &auth} })
	for range 3 {
		c := lease(t, p, ActAs(jwt("ann")))
		if claims, _ := aclauth.ParseClaims(who(t, c)); claims.Issuer != "platform" || claims.Subject != "ann" {
			t.Errorf("sent %+v", claims)
		}
		c.Release()
	}
	if stat := p.Stat(); stat.Exchanges != 1 || stat.AffinityHits != 2 {
		t.Errorf("%+v", stat)
	}
	_, err := p.Acquire(t.Context(), ActAs(jwt("eve")))
	if !errors.Is(err, ErrExchangeRefused) || !strings.Contains(err.Error(), "access_denied") {
		t.Errorf("%v", err)
	}
	if _, err := New(t.Context(), Config{URI: node.URI, CAFile: node.CAFile, UserTokens: &Exchange{Audience: "hugr"},
		Principal: Workload(TokenFile("x"))}); err == nil || !strings.Contains(err.Error(), "Auth") {
		t.Errorf("an exchange with no client: %v", err)
	}
	node.Trust(idp.Issuer("corp"), idp.Issuer("partner"))
	if _, err := New(t.Context(), Config{URI: node.URI, CAFile: node.CAFile, Principal: ClientCredentials("mcp", auth)}); !errors.Is(err, ErrIdPNotChosen) {
		t.Errorf("%v", err)
	}
}

func TestClientCredentialsScope(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, func(url.Values) (int, map[string]any) {
		return 200, map[string]any{"access_token": jwt("svc"), "expires_in": 3600}
	})
	node.Trust(idp.Issuer("corp"))
	auth := Assertion(TokenFile(file(t, "workload.jwt.token")))
	for _, tc := range []struct {
		scopes []string
		want   string
	}{{nil, ""}, {[]string{"api://hugr/.default"}, "api://hugr/.default"}} {
		p := start(t, node, func(c *Config) { c.Principal = ClientCredentials("mcp", auth, tc.scopes...) })
		lease(t, p).Release()
		forms := idp.Forms()
		if form := forms[len(forms)-1]; form.Get("scope") != tc.want || form.Has("scope") != (tc.want != "") {
			t.Errorf("scopes %v: sent %v", tc.scopes, form["scope"])
		}
	}
}

func TestHealthAndRotation(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, func(c *Config) {
		c.MinConns, c.HealthCheckPeriod, c.MaxConnLifetime = 2, 100*time.Millisecond, 600*time.Millisecond
	})
	time.Sleep(400 * time.Millisecond)
	if stat := p.Stat(); stat.Total != 2 {
		t.Errorf("MinConns 2: %+v", stat)
	}
	touched := 0
	for _, call := range node.Calls() {
		if call.Method == "DoAction" && len(call.ActAs()) == 0 {
			touched++
		}
	}
	if touched < 4 {
		t.Errorf("idle sessions were touched %d times", touched)
	}
	time.Sleep(700 * time.Millisecond)
	if _, opened := node.Sessions(); opened < 4 {
		t.Errorf("old sessions stayed: %d opened", opened)
	}
	if stat := p.Stat(); stat.Replaced != 0 {
		t.Errorf("a rotation counted as a loss: %+v", stat)
	}
}

func TestIdleSessionsAboveMinClose(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, func(c *Config) { c.MinConns, c.MaxConnIdleTime = 1, 100*time.Millisecond })
	a, b, c := lease(t, p), lease(t, p), lease(t, p)
	a.Release()
	b.Release()
	c.Release()
	time.Sleep(400 * time.Millisecond)
	if open, _ := node.Sessions(); open != 1 {
		t.Errorf("%d sessions open", open)
	}
}

// A lease released while its call runs in another goroutine: the call stays its user's, and nobody gets the session
// before it has ended - which its context does.
func TestReleaseWhileACallRuns(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, func(c *Config) { c.MaxConns = 1 })
	ann, bob := jwt("ann"), jwt("bob")
	reached, hold := make(chan struct{}), make(chan struct{})
	t.Cleanup(func() { close(hold) })
	var once sync.Once
	node.Fail(func(c fakenode.Call) error {
		if len(c.ActAs()) > 0 && c.ActAs()[0] == ann {
			first := false
			once.Do(func() { first = true; close(reached) })
			if first {
				<-hold
			}
		}
		return nil
	})
	conn := lease(t, p, ActAs(ann))
	running, cancel := context.WithCancel(t.Context())
	defer cancel()
	failed := make(chan error, 1)
	go func() {
		_, err := conn.Exec(running, "UPDATE t SET a = ?", int64(1)) // a prepare, a bind, an execute
		failed <- err
	}()
	<-reached
	conn.Release()
	brief, stop := context.WithTimeout(t.Context(), 200*time.Millisecond)
	defer stop()
	if _, err := p.Acquire(brief, ActAs(bob)); !errors.Is(err, context.DeadlineExceeded) {
		t.Errorf("the session was given to another while a call ran on it: %v", err)
	}
	cancel()
	if err := <-failed; err == nil {
		t.Error("a cancelled call answered")
	}
	next := lease(t, p, ActAs(bob))
	if got := who(t, next); got != bob {
		t.Errorf("bob's call is %s's", got)
	}
	for _, c := range node.Calls() {
		if c.Method == "DoPut" {
			t.Errorf("the update went on, as %v", c.ActAs())
		}
	}
	if _, err := conn.Query(t.Context(), "SELECT who"); !errors.Is(err, ErrReleased) {
		t.Errorf("%v", err)
	}
}

func TestSessionChangedBySQLEndsWithTheLease(t *testing.T) {
	t.Parallel()
	for sql, changes := range map[string]bool{
		"SELECT 1": false, "  -- why\n/* a; b */ (select 1) ; ": false, "INSERT INTO t VALUES (?)": false, "BEGIN": true,
		"SET threads = 1": true, "CREATE TEMP TABLE t AS SELECT 1": true, "SELECT 1; BEGIN": true,
		"/* /* */ SELECT */ BEGIN": true, "selection": true,
	} {
		if changesSession(sql) != changes {
			t.Errorf("%q: changes the session is %v", sql, !changes)
		}
	}
	node := fakenode.Start(t)
	p := start(t, node, nil)
	own := lease(t, p)
	if _, err := own.Exec(t.Context(), "SET threads = 1"); err != nil {
		t.Fatal(err)
	}
	own.Release()
	_ = who(t, lease(t, p, ActAs(jwt("ann"))))
	if _, opened := node.Sessions(); opened != 2 {
		t.Errorf("the session was handed on: %d opened", opened)
	}
}

// A token a header cannot carry is refused: dropped, the call would be the pool's own.
func TestATokenNoHeaderCarries(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	p := start(t, node, nil)
	for _, end := range []string{"\n", "\t", " ", "\x7f", "\u00e9"} {
		token := jwt("ann") + end
		node.Reset()
		_, err := p.Query(t.Context(), ActAs(token), "SELECT who")
		if err == nil || strings.Contains(err.Error(), jwt("ann")) {
			t.Errorf("%q: %v", end, err)
		}
		for _, c := range node.Calls() {
			if c.Method == "GetFlightInfo" || c.Method == "DoGet" {
				t.Errorf("%q: a call went out as %q", end, c.ActAs())
			}
		}
	}
}
