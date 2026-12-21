//go:build e2e

// Package e2e runs the pool against a real node and Keycloak: dev/clients-e2e.sh starts them.
package e2e

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/apache/arrow-go/v18/arrow/array"

	"github.com/hugr-lab/acl-clients/go/aclauth"
	"github.com/hugr-lab/acl-clients/go/aclpool"
)

func work(name string) string { return filepath.Join(os.Getenv("ACL_E2E_WORK"), name) }

func grant(t *testing.T, realm string, form url.Values) string {
	t.Helper()
	response, err := http.PostForm(os.Getenv("ACL_E2E_KC")+"/realms/"+realm+"/protocol/openid-connect/token", form)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	var out struct {
		Token string `json:"access_token"`
		Error string `json:"error"`
	}
	if err := json.NewDecoder(response.Body).Decode(&out); err != nil || out.Token == "" {
		t.Fatalf("no token from %s: %s %v", realm, out.Error, err)
	}
	return out.Token
}

func user(t *testing.T, client, name string) string {
	return grant(t, "e2e", url.Values{"grant_type": {"password"}, "client_id": {client}, "username": {name},
		"password": {name + "-pass"}, "scope": {"openid"}})
}

// workload writes a fresh token of the "pod" where the kubelet would: for-node, or for-idp as an assertion.
func workload(t *testing.T, audience, path string) string {
	t.Helper()
	secret, err := os.ReadFile(work("workload.secret"))
	if err != nil {
		t.Fatal(err)
	}
	token := grant(t, "cluster", url.Values{"grant_type": {"client_credentials"}, "client_id": {"workload"},
		"client_secret": {string(secret)}, "scope": {audience}})
	if err := os.WriteFile(path, []byte(token), 0o600); err != nil {
		t.Fatal(err)
	}
	return token
}

func admin(t *testing.T, sql string) {
	t.Helper()
	f, err := os.OpenFile(work("admin"), os.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	fmt.Fprintln(f, sql)
}

func start(t *testing.T, principal aclpool.Principal, change func(*aclpool.Config)) *aclpool.Pool {
	t.Helper()
	config := aclpool.Config{URI: os.Getenv("ACL_E2E_URI"), CAFile: work("node.crt"), Issuer: "platform",
		Principal: principal, MaxConns: 2}
	if change != nil {
		change(&config)
	}
	p, err := aclpool.New(t.Context(), config)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(p.Close)
	return p
}

func service(client string) aclpool.Principal {
	return aclpool.ClientCredentials(client, aclpool.Secret(aclpool.SecretFile(work(client+".secret"))))
}

const tenants = "SELECT string_agg(DISTINCT tenant, ',' ORDER BY tenant) AS t FROM sales.orders"

func text(rows array.RecordReader, err error) (string, error) {
	if err != nil {
		return "", err
	}
	defer rows.Release()
	out := ""
	for rows.Next() {
		for i := range int(rows.RecordBatch().NumRows()) {
			out += rows.RecordBatch().Column(0).ValueStr(i) + ";"
		}
	}
	return strings.TrimSuffix(out, ";"), rows.Err()
}

// slices checks that a pool acts for two users, each with their own rows, and reads nothing itself.
func slices(t *testing.T, p *aclpool.Pool, client string) {
	t.Helper()
	for name, want := range map[string]string{"ann": "acme", "bob": "globex"} {
		if got, err := text(p.Query(t.Context(), aclpool.ActAs(user(t, client, name)), tenants)); err != nil || got != want {
			t.Errorf("%s reads %q, %v", name, got, err)
		}
	}
	if got, err := text(p.Query(t.Context(), nil, tenants)); err == nil {
		t.Errorf("the pool's own lease reads %q", got)
	}
}

func TestPrincipals(t *testing.T) {
	file, assertion := filepath.Join(t.TempDir(), "token"), filepath.Join(t.TempDir(), "assertion")
	workload(t, "for-node", file)
	workload(t, "for-idp", assertion)
	for name, principal := range map[string]aclpool.Principal{
		"workload":           aclpool.Workload(aclpool.TokenFile(file)),
		"client credentials": service("pool"),
		"client assertion":   aclpool.ClientCredentials("pool-federated", aclpool.Assertion(aclpool.TokenFile(assertion))),
		"native user":        aclpool.NativeUser("nativepool", aclpool.SecretFile(work("native.secret"))),
	} {
		t.Run(name, func(t *testing.T) { slices(t, start(t, principal, nil), "desktop") })
	}
}

func TestIdPNotChosen(t *testing.T) {
	_, err := aclpool.New(t.Context(), aclpool.Config{URI: os.Getenv("ACL_E2E_URI"), CAFile: work("node.crt"), Principal: service("pool")})
	if !errors.Is(err, aclpool.ErrIdPNotChosen) || !strings.Contains(err.Error(), "cluster") {
		t.Errorf("%v", err)
	}
}

func TestExchange(t *testing.T) {
	file, idp := filepath.Join(t.TempDir(), "token"), filepath.Join(t.TempDir(), "assertion")
	workload(t, "for-node", file)
	workload(t, "for-idp", idp)
	// the user's token as the service got it is not the platform's
	if _, err := text(start(t, service("pool"), nil).Query(t.Context(), aclpool.ActAs(user(t, "mcp-front", "ann")), tenants)); !errors.Is(err, aclpool.ErrUserToken) {
		t.Errorf("a token for another audience: %v", err)
	}
	assertion := aclpool.Assertion(aclpool.TokenFile(idp))
	for name, c := range map[string]struct {
		principal aclpool.Principal
		exchange  aclpool.Exchange
	}{
		"the pool's client":       {service("pool"), aclpool.Exchange{Audience: "hugr"}},
		"a workload, no secret":   {aclpool.Workload(aclpool.TokenFile(file)), aclpool.Exchange{Audience: "hugr", ClientID: "pool-federated", Auth: &assertion}},
		"the federated principal": {aclpool.ClientCredentials("pool-federated", assertion), aclpool.Exchange{Audience: "hugr"}},
	} {
		t.Run(name, func(t *testing.T) {
			p := start(t, c.principal, func(config *aclpool.Config) { config.UserTokens = &c.exchange })
			slices(t, p, "mcp-front")
			ann := user(t, "mcp-front", "ann")
			before := p.Stat().Exchanges
			for range 3 {
				if _, err := text(p.Query(t.Context(), aclpool.ActAs(ann), tenants)); err != nil {
					t.Error(err)
				}
			}
			if stat := p.Stat(); stat.Exchanges != before+1 {
				t.Errorf("one user's token was exchanged %d times", stat.Exchanges-before)
			}
		})
	}
	// a token that is not for the client that exchanges it
	p := start(t, service("pool"), func(config *aclpool.Config) { config.UserTokens = &aclpool.Exchange{Audience: "hugr"} })
	if _, err := p.Acquire(t.Context(), aclpool.ActAs(user(t, "desktop", "ann"))); !errors.Is(err, aclpool.ErrExchangeRefused) {
		t.Errorf("%v", err)
	}
}

func TestStatements(t *testing.T) {
	p := start(t, service("pool"), nil)
	ann := user(t, "desktop", "ann")
	c, err := p.Acquire(t.Context(), aclpool.ActAs(ann))
	if err != nil {
		t.Fatal(err)
	}
	defer c.Release()
	for sql, args := range map[string][]any{
		"SELECT count(*) FROM sales.orders WHERE tenant = ? AND id >= ?":             {"acme", 4},
		"SELECT count(*) FROM sales.orders WHERE amount < ? AND ? IS NULL":           {float64(50), nil},
		"SELECT 3 WHERE ?::TIMESTAMPTZ > '2020-01-01' AND ? AND octet_length(?) = 2": {time.Now(), true, []byte{0, 1}},
	} {
		if got, err := text(c.Query(t.Context(), sql, args...)); err != nil || got != "3" {
			t.Errorf("%s: %q %v", sql, got, err)
		}
	}
	if n, err := c.Exec(t.Context(), "INSERT INTO sales.orders (id, tenant, amount) VALUES (?, ?, ?)", 900, "acme", 1); err != nil || n != 1 {
		t.Errorf("insert: %d %v", n, err)
	}
	if n, err := c.Exec(t.Context(), "DELETE FROM sales.orders WHERE id = 900"); err != nil || n != 1 {
		t.Errorf("delete: %d %v", n, err)
	}
	if _, err := c.Exec(t.Context(), "INSERT INTO sales.orders (id, tenant, amount) VALUES (901, 'globex', 1)"); err == nil {
		t.Error("a row outside the user's slice was written")
	}
	if got, err := text(c.Query(t.Context(), "SELECT table_name FROM information_schema.tables WHERE table_catalog = ? ORDER BY 1 LIMIT 10", "sales")); err != nil || got != "big;orders" {
		t.Errorf("the user's catalog: %q %v", got, err)
	}
	for _, sql := range []string{"SET TimeZone = 'UTC'", "USE sales", "CREATE TEMP TABLE x AS SELECT 1", "BEGIN"} {
		if _, err := c.Exec(t.Context(), sql); err == nil {
			t.Errorf("%s ran under act-as", sql)
		}
	}
	// a stream left in the middle, then the session's next statement
	for range 3 {
		rows, err := c.Query(t.Context(), "SELECT id, pad FROM sales.big")
		if err != nil {
			t.Fatal(err)
		}
		if !rows.Next() {
			t.Fatal(rows.Err())
		}
		rows.Release()
		if got, err := text(c.Query(t.Context(), tenants)); err != nil || got != "acme" {
			t.Errorf("after an abandoned stream: %q %v", got, err)
		}
	}
	brief, cancel := context.WithTimeout(t.Context(), 300*time.Millisecond)
	defer cancel()
	_, err = text(c.Query(brief, "SELECT count(*) FROM sales.big a, sales.big b WHERE a.id + b.id = 7"))
	if err == nil {
		t.Error("the deadline did not end the statement")
	}
	if got, err := text(c.Query(t.Context(), tenants)); err != nil || got != "acme" {
		t.Errorf("after a cancelled statement: %q %v", got, err)
	}
}

func TestRefusals(t *testing.T) {
	p := start(t, service("pool"), nil)
	if _, err := text(p.Query(t.Context(), aclpool.ActAs(user(t, "desktop", "eve")), "SELECT 1")); !errors.Is(err, aclpool.ErrActAs) {
		t.Errorf("a role the pool may not act for: %v", err)
	}
	ann := user(t, "desktop", "ann")
	if _, err := text(p.Query(t.Context(), aclpool.ActAs(ann[:len(ann)-6]+"AAAAAA"), "SELECT 1")); !errors.Is(err, aclpool.ErrUserToken) {
		t.Errorf("a forged token: %v", err)
	}
	if got, err := text(p.Query(t.Context(), aclpool.ActAs(ann), tenants)); err != nil || got != "acme" {
		t.Errorf("after the refusals: %q %v", got, err)
	}
}

func TestSessionsKilledUnderThePool(t *testing.T) {
	p := start(t, service("pool"), nil)
	ann := user(t, "desktop", "ann")
	if _, err := text(p.Query(t.Context(), aclpool.ActAs(ann), tenants)); err != nil {
		t.Fatal(err)
	}
	admin(t, `SELECT acl_session_kill(id) FROM (SELECT unnest(regexp_extract_all(acl_sessions(), '"id":"([^"]+)"', 1)) AS id);`)
	time.Sleep(500 * time.Millisecond)
	// at most the first caller sees it
	_, first := text(p.Query(t.Context(), aclpool.ActAs(ann), tenants))
	if first != nil && !errors.Is(first, aclpool.ErrSessionLost) {
		t.Errorf("%v", first)
	}
	if got, err := text(p.Query(t.Context(), aclpool.ActAs(ann), tenants)); err != nil || got != "acme" {
		t.Errorf("%q %v", got, err)
	}
}

func TestBearersRenewed(t *testing.T) {
	file := filepath.Join(t.TempDir(), "token")
	first := workload(t, "for-node", file)
	brief := start(t, service("pool-brief"), nil)
	pod := start(t, aclpool.Workload(aclpool.TokenFile(file)), nil)
	ann := user(t, "desktop", "ann")
	deadline := time.Now().Add(12 * time.Second) // three lives of the brief client's token
	for time.Now().Before(deadline) {
		if got, err := text(brief.Query(t.Context(), aclpool.ActAs(ann), tenants)); err != nil || got != "acme" {
			t.Fatalf("%q %v", got, err)
		}
		time.Sleep(700 * time.Millisecond)
	}
	if second := workload(t, "for-node", file); second == first {
		t.Fatal("the same token")
	}
	if got, err := text(pod.Query(t.Context(), aclpool.ActAs(ann), tenants)); err != nil || got != "acme" {
		t.Errorf("%q %v", got, err)
	}
	if claims, ok := aclauth.ParseClaims(ann); !ok || claims.Subject == "" {
		t.Errorf("%+v", claims)
	}
}

func TestManyUsers(t *testing.T) {
	p := start(t, service("pool"), func(c *aclpool.Config) { c.MaxConns = 4 })
	users := map[string]string{"acme": user(t, "desktop", "ann"), "globex": user(t, "desktop", "bob")}
	var wait sync.WaitGroup
	for range 10 {
		for want, token := range users {
			wait.Go(func() {
				for range 10 {
					if got, err := text(p.Query(t.Context(), aclpool.ActAs(token), tenants)); err != nil || got != want {
						t.Errorf("%s reads %q, %v", want, got, err)
					}
				}
			})
		}
	}
	wait.Wait()
	if stat := p.Stat(); stat.Opened > 4 || stat.Replaced != 0 {
		t.Errorf("%+v", stat)
	}
}
