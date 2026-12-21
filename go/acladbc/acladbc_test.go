package acladbc

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/apache/arrow-adbc/go/adbc"
	"github.com/apache/arrow-adbc/go/driver/flightsql"
	"github.com/apache/arrow-go/v18/arrow/array"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/status"

	"github.com/hugr-lab/acl-clients/go/aclauth"
	"github.com/hugr-lab/acl-clients/go/internal/fakenode"
)

type opts = map[string]string

func connect(t *testing.T, d *Driver, node *fakenode.Node, extra opts) (adbc.Connection, error) {
	t.Helper()
	all := opts{adbc.OptionKeyURI: node.URI, OptionCAFile: node.CAFile}
	for k, v := range extra {
		all[k] = v
	}
	db, err := d.NewDatabase(all)
	if err != nil {
		return nil, err
	}
	t.Cleanup(func() { _ = db.Close() })
	conn, err := db.Open(t.Context())
	if err == nil {
		t.Cleanup(func() { _ = conn.Close() })
	}
	return conn, err
}

func must(t *testing.T, conn adbc.Connection, err error) adbc.Connection {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
	return conn
}

// who runs a query and answers whom the node ran it as.
func who(t *testing.T, conn adbc.Connection) string {
	t.Helper()
	stmt, err := conn.NewStatement()
	if err != nil {
		t.Fatal(err)
	}
	defer stmt.Close()
	if err := stmt.SetSqlQuery("SELECT who"); err != nil {
		t.Fatal(err)
	}
	reader, _, err := stmt.ExecuteQuery(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Release()
	out := ""
	for reader.Next() {
		out = reader.RecordBatch().Column(0).(*array.String).Value(0)
	}
	if err := reader.Err(); err != nil {
		t.Fatal(err)
	}
	return out
}

func codeOf(err error) adbc.Status {
	var e adbc.Error
	if errors.As(err, &e) {
		return e.Code
	}
	return adbc.StatusOK
}

func secretFile(t *testing.T, value string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "secret")
	if err := os.WriteFile(path, []byte(value), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func issuing(subject string) func(url.Values) (int, map[string]any) {
	made := 0
	return func(form url.Values) (int, map[string]any) {
		made++
		if user := form.Get("subject_token"); user != "" {
			claims, _ := aclauth.ParseClaims(user)
			return 200, map[string]any{"access_token": fakenode.JWT("platform", claims.Subject, "x", time.Hour)}
		}
		return 200, map[string]any{"access_token": fakenode.JWT("platform", subject, fmt.Sprint(made), time.Hour)}
	}
}

func TestFlows(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, issuing("svc"))
	node.Trust(idp.Issuer("corp"))
	node.User("ann", "ann-pass", nil)
	workload := fakenode.JWT("cluster", "sa", "", time.Hour)
	file := secretFile(t, workload)
	cases := map[string]struct {
		options opts
		subject string
	}{
		"token":                {opts{OptionToken: fakenode.JWT("x", "mine", "", time.Hour)}, "mine"},
		"password":             {opts{adbc.OptionKeyUsername: "ann", adbc.OptionKeyPassword: "ann-pass"}, "ann"},
		"password from a file": {opts{adbc.OptionKeyUsername: "ann", OptionSecretFile: secretFile(t, "ann-pass"), OptionAccount: "native"}, "ann"},
		"client credentials":   {opts{OptionClient: "svc", OptionSecretFile: secretFile(t, "s")}, "svc"},
		"workload":             {opts{OptionWorkloadTokenFile: file}, "sa"},
		"workload assertion":   {opts{OptionWorkloadSource: "file", OptionWorkloadTokenFile: file, OptionWorkloadUse: "assertion", OptionClient: "svc"}, "svc"},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			conn, err := connect(t, NewDriver(nil), node, c.options)
			claims, _ := aclauth.ParseClaims(who(t, must(t, conn, err)))
			if claims.Subject != c.subject {
				t.Errorf("ran as %q", claims.Subject)
			}
		})
	}
	open, opened := node.Sessions()
	if opened != len(cases) || open != 0 {
		t.Errorf("%d sessions opened, %d left", opened, open)
	}
}

func TestBadOptions(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	for name, c := range map[string]opts{
		"unknown":          {"acl.nonsense": "1"},
		"flow":             {OptionFlow: "magic"},
		"own header":       {flightsql.OptionAuthorizationHeader: "Bearer secret-value"},
		"flight option":    {"adbc.flight.sql.nonsense": "1", OptionToken: "t"},
		"both secrets":     {OptionSecretFile: "a", OptionSecretEnv: "B"},
		"no audience":      {OptionWorkloadSource: "gcp"},
		"no cloud":         {OptionWorkloadSource: "aws", OptionWorkloadAudience: "hugr"},
		"no client":        {OptionSecretFile: "a"},
		"account":          {adbc.OptionKeyUsername: "u", adbc.OptionKeyPassword: "secret-value", OptionAccount: "x"},
		"ca":               {OptionCAFile: "/nowhere/ca.pem", OptionToken: "secret-value"},
		"exchange without": {OptionToken: "secret-value", OptionExchangeClient: "c"},
	} {
		_, err := connect(t, NewDriver(nil), node, c)
		if codeOf(err) != adbc.StatusInvalidArgument || strings.Contains(err.Error(), "secret-value") {
			t.Errorf("%s: %v", name, err)
		}
	}
	if _, err := NewDriver(nil).NewDatabase(opts{adbc.OptionKeyURI: "https://x"}); codeOf(err) != adbc.StatusInvalidArgument {
		t.Error(err)
	}
}

func TestIdPNotChosen(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	a, b := fakenode.StartIdP(t, issuing("a")), fakenode.StartIdP(t, issuing("b"))
	node.Trust(a.Issuer("corp"), b.Issuer("partner"))
	credentials := opts{OptionClient: "svc", OptionSecretFile: secretFile(t, "s")}
	_, err := connect(t, NewDriver(nil), node, credentials)
	if !errors.Is(err, aclauth.ErrIdPNotChosen) || codeOf(err) != adbc.StatusInvalidArgument || !strings.Contains(err.Error(), "partner") {
		t.Errorf("%v", err)
	}
	credentials[OptionIssuer] = "partner"
	conn, err := connect(t, NewDriver(nil), node, credentials)
	if claims, _ := aclauth.ParseClaims(who(t, must(t, conn, err))); claims.Subject != "b" {
		t.Errorf("ran as %q", claims.Subject)
	}
}

func TestBearerRenewedOnAnOpenConnection(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	made := 0
	idp := fakenode.StartIdP(t, func(url.Values) (int, map[string]any) {
		made++
		return 200, map[string]any{"access_token": fakenode.JWT("p", "svc", fmt.Sprint(made), 2*time.Second)}
	})
	node.Trust(idp.Issuer("corp"))
	conn, err := connect(t, NewDriver(nil), node, opts{OptionClient: "svc", OptionSecretFile: secretFile(t, "s")})
	first := who(t, must(t, conn, err))
	time.Sleep(2100 * time.Millisecond)
	if second := who(t, conn); second == first {
		t.Error("an expired bearer was sent")
	}
	for _, call := range node.Calls() {
		if n := len(call.Header.Get("authorization")); call.Method != "Handshake" && n != 1 {
			t.Errorf("%s carried %d authorization headers", call.Method, n)
		}
	}
	if _, opened := node.Sessions(); opened != 1 {
		t.Errorf("%d sessions", opened)
	}
}

func TestSignInKeptByTheDriver(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, issuing("svc"))
	node.Trust(idp.Issuer("corp"))
	d, credentials := NewDriver(nil), opts{OptionClient: "svc", OptionSecretFile: secretFile(t, "s")}
	for range 3 {
		if _, err := connect(t, d, node, credentials); err != nil {
			t.Fatal(err)
		}
	}
	if n := len(idp.Forms()); n != 1 {
		t.Errorf("signed in %d times", n)
	}
	// a wrong password never gets the right one's bearer
	node.User("ann", "right", nil)
	if _, err := connect(t, d, node, opts{adbc.OptionKeyUsername: "ann", adbc.OptionKeyPassword: "right"}); err != nil {
		t.Fatal(err)
	}
	_, err := connect(t, d, node, opts{adbc.OptionKeyUsername: "ann", adbc.OptionKeyPassword: "wrong-pass"})
	if codeOf(err) != adbc.StatusUnauthenticated || strings.Contains(err.Error(), "wrong-pass") {
		t.Errorf("%v", err)
	}
}

func TestActAs(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, issuing("svc"))
	node.Trust(idp.Issuer("corp"))
	pool, user := fakenode.JWT("cluster", "pool", "", time.Hour), fakenode.JWT("idp", "ann", "", time.Hour)
	conn, err := connect(t, NewDriver(nil), node, opts{OptionToken: pool})
	options := must(t, conn, err).(adbc.GetSetOptions)
	node.Reset()
	if err := options.SetOption(OptionActAs, user); err != nil {
		t.Fatal(err)
	}
	if got := who(t, conn); got != user {
		t.Errorf("ran as %s", got)
	}
	// a prepared statement: made, bound, run, closed
	stmt, err := conn.NewStatement()
	if err != nil {
		t.Fatal(err)
	}
	if err := errors.Join(stmt.SetSqlQuery("SELECT who"), stmt.Prepare(t.Context())); err != nil {
		t.Fatal(err)
	}
	reader, _, err := stmt.ExecuteQuery(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	for reader.Next() {
	}
	reader.Release()
	if err := stmt.Close(); err != nil {
		t.Fatal(err)
	}
	// ... and the catalog's calls (the fake answers none; what matters is what they carried)
	if reader, err := conn.GetTableTypes(t.Context()); err == nil {
		reader.Release()
	}
	methods := map[string]int{}
	for _, call := range node.Calls() {
		methods[call.Method]++
		if got := call.ActAs(); len(got) != 1 || got[0] != user || call.Bearer() != pool {
			t.Errorf("%s: act-as %d", call.Method, len(got))
		}
	}
	if methods["GetFlightInfo"] < 3 || methods["DoGet"] < 2 || methods["DoAction"] < 2 {
		t.Errorf("calls %v", methods)
	}
	changes := opts{adbc.OptionKeyAutoCommit: "false", adbc.OptionKeyCurrentCatalog: "x",
		flightsql.OptionSessionOptionPrefix + "a": "1", flightsql.OptionEraseSessionOptionPrefix + "a": ""}
	for key, value := range changes {
		if err := options.SetOption(key, value); codeOf(err) != adbc.StatusInvalidState {
			t.Errorf("%s under act-as: %v", key, err)
		}
	}
	if value, err := options.GetOption(OptionActAs); err == nil || value != "" {
		t.Error("the user's token was read back")
	}
	if err := options.SetOption(OptionActAs, ""); err != nil {
		t.Fatal(err)
	}
	if got := who(t, conn); got != pool {
		t.Errorf("after the clear ran as %s", got)
	}
	if err := options.SetOption(adbc.OptionKeyAutoCommit, "false"); err != nil {
		t.Fatal(err)
	}
	if err := options.SetOption(OptionActAs, user); codeOf(err) != adbc.StatusInvalidState {
		t.Errorf("act-as inside a transaction: %v", err)
	}
}

func TestActAsExchanged(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	idp := fakenode.StartIdP(t, issuing("svc"))
	node.Trust(idp.Issuer("corp"))
	conn, err := connect(t, NewDriver(nil), node, opts{OptionClient: "svc", OptionSecretFile: secretFile(t, "s"),
		OptionExchangeAudience: "hugr", OptionExchangeParamPrefix + "x": "1"})
	options := must(t, conn, err).(adbc.GetSetOptions)
	if err := options.SetOption(OptionActAs, fakenode.JWT("mcp", "ann", "", time.Hour)); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if claims, _ := aclauth.ParseClaims(who(t, conn)); claims.Issuer != "platform" || claims.Subject != "ann" {
			t.Errorf("sent %+v", claims)
		}
	}
	forms := idp.Forms()
	if len(forms) != 2 || forms[1].Get("client_id") != "svc" || forms[1].Get("client_secret") != "s" || forms[1].Get("x") != "1" {
		t.Errorf("%d forms", len(forms))
	}
}

func TestNoTokenInAnError(t *testing.T) {
	t.Parallel()
	node := fakenode.Start(t)
	pool, user := fakenode.JWT("cluster", "pool", "", time.Hour), fakenode.JWT("idp", "ann", "", time.Hour)
	conn, err := connect(t, NewDriver(nil), node, opts{OptionToken: pool})
	options := must(t, conn, err).(adbc.GetSetOptions)
	if err := options.SetOption(OptionActAs, user); err != nil {
		t.Fatal(err)
	}
	node.Fail(func(fakenode.Call) error {
		return status.Error(codes.PermissionDenied, "acl: may not act for this user")
	})
	stmt, _ := conn.NewStatement()
	defer stmt.Close()
	_ = stmt.SetSqlQuery("SELECT 1")
	_, _, err = stmt.ExecuteQuery(context.Background())
	if codeOf(err) != adbc.StatusUnauthorized || !strings.Contains(err.Error(), "may not act") {
		t.Errorf("%v", err)
	}
	text := fmt.Sprintf("%v %+v %#v", err, err, err)
	if strings.Contains(text, user) || strings.Contains(text, pool) {
		t.Error("the error carries a token")
	}
	node.Fail(nil)
}
