// Package fakenode is a duckdb-acl node and an identity provider as far as a client can tell them: the door's
// handshakes, sessions by cookie, the act-as header, and what each call carried. For this module's tests only.
package fakenode

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/apache/arrow-go/v18/arrow"
	"github.com/apache/arrow-go/v18/arrow/array"
	"github.com/apache/arrow-go/v18/arrow/flight"
	"github.com/apache/arrow-go/v18/arrow/flight/flightsql"
	"github.com/apache/arrow-go/v18/arrow/memory"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

// Call is one RPC as it arrived.
type Call struct {
	Method string // GetFlightInfo, DoGet, DoAction, DoPut, Handshake
	Header metadata.MD
}

// Bearer is the call's token.
func (c Call) Bearer() string { return strings.TrimPrefix(first(c.Header, "authorization"), "Bearer ") }

// ActAs is the call's x-acl-act-as; every value, so a doubled header shows.
func (c Call) ActAs() []string { return c.Header.Get("x-acl-act-as") }

// Session is the session the call's cookie names.
func (c Call) Session() string { return cookie(c.Header) }

func first(md metadata.MD, name string) string {
	if v := md.Get(name); len(v) > 0 {
		return v[0]
	}
	return ""
}

func cookie(md metadata.MD) string {
	for _, line := range md.Get("cookie") {
		for _, part := range strings.Split(line, ";") {
			if name, value, ok := strings.Cut(strings.TrimSpace(part), "="); ok && name == "acl_session" {
				return strings.Trim(value, `"`)
			}
		}
	}
	return ""
}

// Node is a running fake node.
type Node struct {
	flightsql.BaseServer
	URI    string
	CAFile string

	mu       sync.Mutex
	issuers  []map[string]any
	users    map[string]string // native users
	ticket   func(user string) string
	calls    []Call
	sessions map[string]bool
	opened   int
	fail     func(Call) error
	server   *grpc.Server
}

// Start runs a node over TLS until the test ends.
func Start(t testing.TB) *Node {
	t.Helper()
	cert, caFile := certificate(t)
	n := &Node{CAFile: caFile, users: map[string]string{}, sessions: map[string]bool{},
		ticket: func(user string) string { return Ticket(user, time.Hour) }}
	n.Alloc = memory.DefaultAllocator
	_ = n.RegisterSqlInfo(flightsql.SqlInfoFlightSqlServerTransaction, int32(flightsql.SqlTransactionTransaction))
	n.server = grpc.NewServer(grpc.Creds(credentials.NewServerTLSFromCert(&cert)),
		grpc.UnaryInterceptor(func(ctx context.Context, req any, info *grpc.UnaryServerInfo, next grpc.UnaryHandler) (any, error) {
			if err := n.arrive(ctx, info.FullMethod, func(md metadata.MD) error { return grpc.SetHeader(ctx, md) }); err != nil {
				return nil, err
			}
			return next(ctx, req)
		}),
		grpc.StreamInterceptor(func(srv any, stream grpc.ServerStream, info *grpc.StreamServerInfo, next grpc.StreamHandler) error {
			if err := n.arrive(stream.Context(), info.FullMethod, stream.SetHeader); err != nil {
				return err
			}
			return next(srv, stream)
		}))
	flight.RegisterFlightServiceServer(n.server, door{flightsql.NewFlightServer(n), n})
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	go func() { _ = n.server.Serve(listener) }()
	t.Cleanup(n.server.Stop)
	n.URI = "grpc+tls://" + listener.Addr().String()
	return n
}

func (n *Node) with(change func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	change()
}

// Trust sets what discover-auth answers.
func (n *Node) Trust(issuers ...map[string]any) { n.with(func() { n.issuers = issuers }) }

// User adds a native user; ticket makes what the sign-in answers (nil: an hour's ticket).
func (n *Node) User(name, password string, ticket func(user string) string) {
	n.with(func() {
		n.users[name] = password
		if ticket != nil {
			n.ticket = ticket
		}
	})
}

// Fail judges each call before it runs; nil judges none.
func (n *Node) Fail(judge func(Call) error) { n.with(func() { n.fail = judge }) }

// Forget ends every session, as a restarted node does.
func (n *Node) Forget() { n.with(func() { n.sessions = map[string]bool{} }) }

// Stop ends the node.
func (n *Node) Stop() { n.server.Stop() }

// Calls answers the calls since the last Reset.
func (n *Node) Calls() []Call {
	n.mu.Lock()
	defer n.mu.Unlock()
	return append([]Call(nil), n.calls...)
}

// Reset forgets the recorded calls.
func (n *Node) Reset() { n.with(func() { n.calls = nil }) }

// Sessions answers how many sessions are open and how many were ever opened.
func (n *Node) Sessions() (open, opened int) {
	n.mu.Lock()
	defer n.mu.Unlock()
	return len(n.sessions), n.opened
}

func (n *Node) arrive(ctx context.Context, method string, setHeader func(metadata.MD) error) error {
	md, _ := metadata.FromIncomingContext(ctx)
	call := Call{Method: method[strings.LastIndex(method, "/")+1:], Header: md.Copy()}
	n.mu.Lock()
	n.calls = append(n.calls, call)
	fail := n.fail
	n.mu.Unlock()
	if call.Method == "Handshake" {
		return nil
	}
	if fail != nil { // it may hold this call while others go on
		if err := fail(call); err != nil {
			return err
		}
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	if call.Bearer() == "" {
		return status.Error(codes.Unauthenticated, "acl: authentication failed")
	}
	id := call.Session()
	if id == "" {
		if len(call.ActAs()) > 0 {
			return status.Error(codes.InvalidArgument, "acl: x-acl-act-as needs a session")
		}
		n.opened++
		id = fmt.Sprintf("s%d", n.opened)
		n.sessions[id] = true
		return setHeader(metadata.Pairs("set-cookie", "acl_session="+id))
	}
	if !n.sessions[id] {
		return status.Error(codes.Unauthenticated, "acl: session expired")
	}
	return nil
}

type door struct {
	flight.FlightServer
	n *Node
}

func (d door) Handshake(stream flight.FlightService_HandshakeServer) error {
	message, err := stream.Recv()
	if err != nil && !errors.Is(err, io.EOF) {
		return err
	}
	d.n.mu.Lock()
	defer d.n.mu.Unlock()
	if string(message.GetPayload()) == "discover-auth" {
		issuers := d.n.issuers
		if issuers == nil {
			issuers = []map[string]any{}
		}
		document, _ := json.Marshal(map[string]any{"issuers": issuers})
		return stream.Send(&flight.HandshakeResponse{Payload: document})
	}
	md, _ := metadata.FromIncomingContext(stream.Context())
	basic, ok := strings.CutPrefix(first(md, "authorization"), "Basic ")
	if !ok {
		return nil
	}
	plain, _ := base64.RawStdEncoding.DecodeString(strings.TrimRight(basic, "="))
	user, password, _ := strings.Cut(string(plain), ":")
	if want, known := d.n.users[user]; !known || want != password || first(md, "x-acl-sign-in") == "idp" {
		return status.Error(codes.Unauthenticated, "acl: authentication failed")
	}
	return stream.SetHeader(metadata.Pairs("authorization", "Bearer "+d.n.ticket(user)))
}

var schema = arrow.NewSchema([]arrow.Field{{Name: "who", Type: arrow.BinaryTypes.String}}, nil)

// rows is one row: who the call ran as - the act-as token, else the bearer.
func rows(ctx context.Context) (*arrow.Schema, <-chan flight.StreamChunk, error) {
	md, _ := metadata.FromIncomingContext(ctx)
	who := first(md, "x-acl-act-as")
	if who == "" {
		who = strings.TrimPrefix(first(md, "authorization"), "Bearer ")
	}
	builder := array.NewRecordBuilder(memory.DefaultAllocator, schema)
	defer builder.Release()
	builder.Field(0).(*array.StringBuilder).Append(who)
	out := make(chan flight.StreamChunk, 1)
	out <- flight.StreamChunk{Data: builder.NewRecordBatch()}
	close(out)
	return schema, out, nil
}

func info(ticket []byte, desc *flight.FlightDescriptor) *flight.FlightInfo {
	return &flight.FlightInfo{Endpoint: []*flight.FlightEndpoint{{Ticket: &flight.Ticket{Ticket: ticket}}},
		FlightDescriptor: desc, Schema: flight.SerializeSchema(schema, memory.DefaultAllocator),
		TotalRecords: -1, TotalBytes: -1}
}

func (n *Node) GetFlightInfoStatement(_ context.Context, q flightsql.StatementQuery, desc *flight.FlightDescriptor) (*flight.FlightInfo, error) {
	ticket, err := flightsql.CreateStatementQueryTicket([]byte(q.GetQuery()))
	return info(ticket, desc), err
}

func (n *Node) DoGetStatement(ctx context.Context, _ flightsql.StatementQueryTicket) (*arrow.Schema, <-chan flight.StreamChunk, error) {
	return rows(ctx)
}

func (n *Node) CreatePreparedStatement(context.Context, flightsql.ActionCreatePreparedStatementRequest) (flightsql.ActionCreatePreparedStatementResult, error) {
	return flightsql.ActionCreatePreparedStatementResult{Handle: []byte("p"), DatasetSchema: schema,
		ParameterSchema: arrow.NewSchema([]arrow.Field{{Name: "1", Type: arrow.BinaryTypes.String}}, nil)}, nil
}

func (n *Node) ClosePreparedStatement(context.Context, flightsql.ActionClosePreparedStatementRequest) error {
	return nil
}

func (n *Node) DoPutPreparedStatementQuery(_ context.Context, _ flightsql.PreparedStatementQuery, r flight.MessageReader, _ flight.MetadataWriter) ([]byte, error) {
	for r.Next() {
	}
	return []byte("p"), nil
}

func (n *Node) DoPutPreparedStatementUpdate(_ context.Context, _ flightsql.PreparedStatementUpdate, r flight.MessageReader) (int64, error) {
	for r.Next() {
	}
	return 1, nil
}

func (n *Node) GetFlightInfoPreparedStatement(_ context.Context, _ flightsql.PreparedStatementQuery, desc *flight.FlightDescriptor) (*flight.FlightInfo, error) {
	return info(desc.Cmd, desc), nil
}

func (n *Node) DoGetPreparedStatement(ctx context.Context, _ flightsql.PreparedStatementQuery) (*arrow.Schema, <-chan flight.StreamChunk, error) {
	return rows(ctx)
}

func (n *Node) DoPutCommandStatementUpdate(context.Context, flightsql.StatementUpdate) (int64, error) {
	return 1, nil
}

func (n *Node) GetFlightInfoCatalogs(_ context.Context, desc *flight.FlightDescriptor) (*flight.FlightInfo, error) {
	return info(desc.Cmd, desc), nil
}

func (n *Node) BeginTransaction(context.Context, flightsql.ActionBeginTransactionRequest) ([]byte, error) {
	return []byte("t"), nil
}

func (n *Node) EndTransaction(context.Context, flightsql.ActionEndTransactionRequest) error {
	return nil
}

func (n *Node) GetSessionOptions(context.Context, *flight.GetSessionOptionsRequest) (*flight.GetSessionOptionsResult, error) {
	return &flight.GetSessionOptionsResult{}, nil
}

func (n *Node) SetSessionOptions(context.Context, *flight.SetSessionOptionsRequest) (*flight.SetSessionOptionsResult, error) {
	return &flight.SetSessionOptionsResult{}, nil
}

func (n *Node) CloseSession(ctx context.Context, _ *flight.CloseSessionRequest) (*flight.CloseSessionResult, error) {
	md, _ := metadata.FromIncomingContext(ctx)
	n.with(func() { delete(n.sessions, cookie(md)) })
	return &flight.CloseSessionResult{Status: flight.CloseSessionResultClosed}, nil
}

// IdP is a running fake identity provider.
type IdP struct {
	URL string

	mu     sync.Mutex
	forms  []url.Values
	answer func(form url.Values) (int, map[string]any)
}

// StartIdP runs an identity provider whose token endpoint answers by answer.
func StartIdP(t testing.TB, answer func(form url.Values) (int, map[string]any)) *IdP {
	t.Helper()
	p := &IdP{answer: answer}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /.well-known/openid-configuration", func(w http.ResponseWriter, _ *http.Request) {
		_ = json.NewEncoder(w).Encode(map[string]any{"issuer": p.URL, "token_endpoint": p.URL + "/token",
			"device_authorization_endpoint": p.URL + "/device", "authorization_endpoint": p.URL + "/auth"})
	})
	mux.HandleFunc("POST /", func(w http.ResponseWriter, r *http.Request) {
		_ = r.ParseForm()
		form := url.Values{"_path": {r.URL.Path}}
		for k, v := range r.PostForm {
			form[k] = v
		}
		p.mu.Lock()
		p.forms = append(p.forms, form)
		code, body := p.answer(form)
		p.mu.Unlock()
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(code)
		_ = json.NewEncoder(w).Encode(body)
	})
	server := httptest.NewServer(mux)
	t.Cleanup(server.Close)
	p.URL = server.URL
	return p
}

// Forms answers what was posted, the path under _path.
func (p *IdP) Forms() []url.Values {
	p.mu.Lock()
	defer p.mu.Unlock()
	return append([]url.Values(nil), p.forms...)
}

// Issuer is the provider as a door names it.
func (p *IdP) Issuer(name string, clients ...map[string]any) map[string]any {
	return map[string]any{"name": name, "issuer": p.URL, "token_endpoint": p.URL + "/token",
		"device_authorization_endpoint": p.URL + "/device", "authorization_endpoint": p.URL + "/auth", "clients": clients}
}

// JWT makes an unsigned token of an issuer and a subject; tag tells two of them apart.
func JWT(issuer, subject, tag string, lifetime time.Duration) string {
	return token("e30", map[string]any{"iss": issuer, "sub": subject, "jti": tag, "exp": time.Now().Add(lifetime).Unix()})
}

// Ticket makes a native user's ticket.
func Ticket(user string, lifetime time.Duration) string {
	return token("acl1", map[string]any{"sub": user, "exp": time.Now().Add(lifetime).Unix()})
}

func token(head string, claims map[string]any) string {
	payload, _ := json.Marshal(claims)
	return head + "." + base64.RawURLEncoding.EncodeToString(payload) + ".c2ln"
}

func certificate(t testing.TB) (tls.Certificate, string) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	template := &x509.Certificate{SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "fake node"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour), IsCA: true,
		BasicConstraintsValid: true, KeyUsage: x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, IPAddresses: []net.IP{net.IPv4(127, 0, 0, 1)}}
	der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	file := filepath.Join(t.TempDir(), "ca.pem")
	if err := os.WriteFile(file, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}), 0o600); err != nil {
		t.Fatal(err)
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}, file
}
