package aclauth

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"os"
	"strings"
	"time"

	"github.com/apache/arrow-go/v18/arrow/flight"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
)

const (
	discoveryTimeout = 15 * time.Second
	// the door runs an IdP's password grant for a user it does not know: the IdP's time too
	doorSignInTimeout = 60 * time.Second
)

// Door is a node's Flight SQL door, or the platform's front before it.
type Door struct {
	URI        string // grpc+tls://host:port; grpc+tcp:// for a node without TLS
	CAFile     string // a PEM bundle trusted instead of the system's; read when a connection opens
	SkipVerify bool   // a dev node's self-signed certificate
}

// Issuer is an identity provider the door trusts, as its discovery answers it.
type Issuer struct {
	Name                  string       `json:"name"`
	URL                   string       `json:"issuer"`
	TokenEndpoint         string       `json:"token_endpoint"`
	DeviceEndpoint        string       `json:"device_authorization_endpoint"`
	AuthorizationEndpoint string       `json:"authorization_endpoint"`
	Clients               []DoorClient `json:"clients"`
}

// DoorClient is a client of an issuer a person's sign-in may run as.
type DoorClient struct {
	Name     string   `json:"name"`
	ClientID string   `json:"client_id"`
	Flows    []string `json:"flows"`
}

func (c DoorClient) runs(flow string) bool {
	for _, f := range c.Flows {
		if f == flow {
			return true
		}
	}
	return false
}

func (i Issuer) String() string {
	if i.Name == "" || i.Name == i.URL {
		return i.URL
	}
	return i.Name + " (" + i.URL + ")"
}

// signsIn tells an identity provider from an issuer that only signs tokens (a Kubernetes cluster's): one has a token
// endpoint, or - when the node could not read it just now - clients.
func (i Issuer) signsIn() bool { return i.TokenEndpoint != "" || len(i.Clients) > 0 }

func (d Door) target() (host string, secure bool, err error) {
	u, err := url.Parse(d.URI)
	if err != nil || u.Host == "" {
		return "", false, errors.New("the node's address is grpc+tls://host:port")
	}
	if u.User != nil {
		return "", false, errors.New("the node's address carries no user or password")
	}
	switch u.Scheme {
	case "grpc+tls":
		return u.Host, true, nil
	case "grpc", "grpc+tcp":
		return u.Host, false, nil
	default:
		return "", false, fmt.Errorf("the node's address is grpc+tls://host:port, not %s://", u.Scheme)
	}
}

// Secure tells whether the door is reached over TLS.
func (d Door) Secure() bool {
	_, secure, err := d.target()
	return err == nil && secure
}

// Validate checks the address and that the CA file can be read.
func (d Door) Validate() error {
	if _, _, err := d.target(); err != nil {
		return err
	}
	_, err := d.CA()
	return err
}

// CA reads the PEM bundle of CAFile; empty when none is set.
func (d Door) CA() ([]byte, error) {
	if d.CAFile == "" {
		return nil, nil
	}
	pem, err := os.ReadFile(d.CAFile)
	if err != nil {
		return nil, fmt.Errorf("the node's CA: %w", err)
	}
	if !x509.NewCertPool().AppendCertsFromPEM(pem) {
		return nil, fmt.Errorf("the node's CA: %s holds no PEM certificate", d.CAFile)
	}
	return pem, nil
}

func (d Door) dial(ctx context.Context) (flight.Client, error) {
	host, secure, err := d.target()
	if err != nil {
		return nil, err
	}
	creds := insecure.NewCredentials()
	if secure {
		config := &tls.Config{MinVersion: tls.VersionTLS12, InsecureSkipVerify: d.SkipVerify}
		pem, err := d.CA()
		if err != nil {
			return nil, err
		}
		if pem != nil {
			config.RootCAs = x509.NewCertPool()
			config.RootCAs.AppendCertsFromPEM(pem)
		}
		creds = credentials.NewTLS(config)
	}
	return flight.NewClientWithMiddlewareCtx(ctx, host, nil, nil, grpc.WithTransportCredentials(creds))
}

// Discover asks the door which issuers it trusts. It needs no credential.
func (d Door) Discover(ctx context.Context) ([]Issuer, error) {
	ctx, cancel := context.WithTimeout(ctx, discoveryTimeout)
	defer cancel()
	client, err := d.dial(ctx)
	if err != nil {
		return nil, err
	}
	defer client.Close()
	answer, _, err := handshake(ctx, client, []byte("discover-auth"))
	if err != nil {
		return nil, fmt.Errorf("the node did not answer which identity provider it trusts: %w", err)
	}
	if len(answer) == 0 {
		return nil, nil // a door that predates discovery
	}
	var document struct {
		Issuers []Issuer `json:"issuers"`
	}
	if err := json.Unmarshal(answer, &document); err != nil {
		return nil, errors.New("the node's answer about its identity providers is not JSON")
	}
	return document.Issuers, nil
}

func handshake(ctx context.Context, client flight.Client, payload []byte) (answer []byte, header metadata.MD, err error) {
	stream, err := client.Handshake(ctx)
	if err != nil {
		return nil, nil, err
	}
	// a send that fails has its reason in Recv
	if err := stream.Send(&flight.HandshakeRequest{Payload: payload}); err != nil && !errors.Is(err, io.EOF) {
		return nil, nil, err
	}
	if err := stream.CloseSend(); err != nil {
		return nil, nil, err
	}
	for {
		message, err := stream.Recv()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return nil, nil, err
		}
		answer = append(answer, message.GetPayload()...)
	}
	header, err = stream.Header()
	if err != nil {
		return nil, nil, err
	}
	return answer, metadata.Join(header, stream.Trailer()), nil
}

// Account says whose a password sign-in is (duckdb-acl spec 206).
type Account string

const (
	AccountAuto   Account = "auto"   // the node's own user first, then its one password client
	AccountNative Account = "native" // a user of the node's own
	AccountIdP    Account = "idp"    // an identity provider's
)

// passwordSignIn has the door judge a password and answers the bearer.
func (d Door) passwordSignIn(ctx context.Context, account Account, issuer, client, user, password string) (string, error) {
	if !d.Secure() {
		return "", errors.New("a password is sent to a node over TLS only (grpc+tls://)")
	}
	ctx, cancel := context.WithTimeout(ctx, doorSignInTimeout)
	defer cancel()
	conn, err := d.dial(ctx)
	if err != nil {
		return "", err
	}
	defer conn.Close()
	headers := []string{"authorization", "Basic " + base64.StdEncoding.EncodeToString([]byte(user+":"+password))}
	if account == AccountNative || account == AccountIdP {
		headers = append(headers, "x-acl-sign-in", string(account))
	}
	if account != AccountNative {
		if issuer != "" {
			headers = append(headers, "x-acl-issuer", issuer)
		}
		if client != "" {
			headers = append(headers, "x-acl-client", client)
		}
	}
	_, header, err := handshake(metadata.AppendToOutgoingContext(ctx, headers...), conn, nil)
	if err != nil {
		s := status.Convert(err)
		switch s.Code() {
		case codes.Unauthenticated, codes.PermissionDenied, codes.InvalidArgument:
			return "", fmt.Errorf("%w: the node refused %s: %s", ErrRefused, user, s.Message())
		}
		return "", fmt.Errorf("the node did not answer the sign-in: %w", err)
	}
	for _, value := range header.Get("authorization") {
		if len(value) > 7 && strings.EqualFold(value[:7], "Bearer ") {
			return strings.TrimSpace(value[7:]), nil
		}
	}
	return "", errors.New("the node answered the sign-in without a bearer")
}
