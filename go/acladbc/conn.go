package acladbc

import (
	"context"
	"errors"
	"log/slog"
	"maps"
	"strings"
	"sync"

	"github.com/apache/arrow-adbc/go/adbc"
	"github.com/apache/arrow-adbc/go/driver/flightsql"
	"github.com/apache/arrow-go/v18/arrow"
	"github.com/apache/arrow-go/v18/arrow/array"
	"github.com/apache/arrow-go/v18/arrow/memory"
	"google.golang.org/grpc"

	"github.com/hugr-lab/acl-clients/go/aclauth"
)

// Config opens connections in Go without the options of a [Driver] - what a pool uses.
type Config struct {
	Door      aclauth.Door
	Principal aclauth.TokenSource
	// UserTokens exchanges the token of Conn.ActAs for the platform's; nil sends it as it is.
	UserTokens *aclauth.Exchanger
	// Options are the Flight SQL driver's own.
	Options   map[string]string
	Allocator memory.Allocator
	Logger    *slog.Logger
}

// binding puts the principal's bearer, and the user's token while the connection acts for one, on every call the
// connection makes - the catalog's, a prepared statement's close and an ingest's included.
type binding struct {
	secure    bool
	principal aclauth.TokenSource
	exchange  *aclauth.Exchanger

	mu   sync.Mutex
	user aclauth.TokenSource
}

func (b *binding) GetRequestMetadata(ctx context.Context, _ ...string) (map[string]string, error) {
	b.mu.Lock()
	user := b.user // before a renewal that may take its time: the call is this user's
	b.mu.Unlock()
	bearer, err := b.principal.Token(ctx)
	if err != nil {
		return nil, err
	}
	if !sendable(bearer) {
		return nil, errors.New("the connection's token is empty or has a character no token has")
	}
	headers := map[string]string{"authorization": "Bearer " + bearer}
	if user == nil {
		return headers, nil
	}
	token, err := user.Token(ctx)
	if err != nil {
		return nil, err
	}
	if b.exchange != nil {
		if token, err = b.exchange.Exchange(ctx, token); err != nil {
			return nil, err
		}
	}
	if token == "" {
		return nil, errors.New("the user's token is empty") // never the pool's own rights instead of the user's
	}
	if !sendable(token) {
		return nil, errors.New("the user's token has a character no token has")
	}
	headers["x-acl-act-as"] = token
	return headers, nil
}

// sendable tells a token a header can carry: printable ASCII with no space.
func sendable(token string) bool {
	return token != "" && strings.IndexFunc(token, func(r rune) bool { return r <= 0x20 || r >= 0x7f }) < 0
}

func (b *binding) RequireTransportSecurity() bool { return b.secure }

func (b *binding) set(user aclauth.TokenSource) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.user = user
}

func (b *binding) acting() bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.user != nil
}

// Conn is one session on a node: an [adbc.Connection] of the Flight SQL driver whose calls carry a fresh bearer.
type Conn struct {
	inner       adbc.Connection
	db          adbc.Database
	bind        *binding
	transaction bool // autocommit is off
}

var (
	_ adbc.Connection              = (*Conn)(nil)
	_ adbc.GetSetOptions           = (*Conn)(nil)
	_ adbc.ConnectionGetStatistics = (*Conn)(nil)
)

// Open signs in when needed and opens a session with a call that runs nothing, so its cookie is there before the
// first statement and a refusal is Open's.
func Open(ctx context.Context, config Config) (*Conn, error) {
	if config.Principal == nil {
		return nil, invalid("no principal to sign in as")
	}
	if err := config.Door.Validate(); err != nil {
		return nil, failed(err)
	}
	if source, ok := config.Principal.(interface{ SignIn(context.Context) error }); ok {
		if err := source.SignIn(ctx); err != nil {
			return nil, failed(err)
		}
	} else if _, err := config.Principal.Token(ctx); err != nil {
		return nil, failed(err)
	}
	bind := &binding{secure: config.Door.Secure(), principal: config.Principal, exchange: config.UserTokens}
	db, err := newDatabase(config, grpc.WithPerRPCCredentials(bind))
	if err != nil {
		return nil, err
	}
	inner, err := db.Open(ctx)
	if err != nil {
		_ = db.Close()
		return nil, err
	}
	conn := &Conn{inner: inner, db: db, bind: bind}
	if err := conn.Touch(ctx); err != nil {
		go func() { _ = conn.Close() }() // a node that does not answer would hold it
		return nil, err
	}
	return conn, nil
}

func newDatabase(config Config, options ...grpc.DialOption) (adbc.Database, error) {
	opts := map[string]string{flightsql.OptionCookieMiddleware: adbc.OptionValueEnabled}
	maps.Copy(opts, config.Options)
	opts[adbc.OptionKeyURI] = config.Door.URI
	if config.Door.SkipVerify {
		opts[flightsql.OptionSSLSkipVerify] = adbc.OptionValueEnabled
	}
	pem, err := config.Door.CA()
	if err != nil {
		return nil, failed(err)
	}
	if pem != nil {
		opts[flightsql.OptionSSLRootCerts] = string(pem)
	}
	alloc := config.Allocator
	if alloc == nil {
		alloc = memory.DefaultAllocator
	}
	db, err := flightsql.NewDriver(alloc).NewDatabaseWithOptions(opts, options...)
	if err != nil {
		return nil, err
	}
	if logging, ok := db.(adbc.DatabaseLogging); ok && config.Logger != nil {
		logging.SetLogger(config.Logger)
	}
	return db, nil
}

// Touch asks the node for the session's options: it runs nothing and keeps the session from its idle end.
func (c *Conn) Touch(ctx context.Context) error {
	done := make(chan error, 1)
	go func() { // the driver gives this call no context
		_, err := c.inner.(adbc.GetSetOptions).GetOption(flightsql.OptionSessionOptions)
		done <- err
	}()
	select {
	case err := <-done:
		return err
	case <-ctx.Done():
		return ctx.Err()
	}
}

// ActAs has every later call carry the user's token; nil is the connection's own principal again. Statements made
// before belong to whom they were made for: close them first.
func (c *Conn) ActAs(user aclauth.TokenSource) error {
	if user != nil && c.transaction {
		return refused("a connection in a transaction cannot act for a user")
	}
	c.bind.set(user)
	return nil
}

func invalid(message string) error {
	return adbc.Error{Msg: "[acl] " + message, Code: adbc.StatusInvalidArgument}
}

func refused(message string) error {
	return adbc.Error{Msg: "[acl] " + message, Code: adbc.StatusInvalidState}
}

// callError is an ADBC error that keeps its cause for errors.Is.
type callError struct {
	adbc  adbc.Error
	cause error
}

func (e *callError) Error() string   { return e.adbc.Error() }
func (e *callError) Unwrap() []error { return []error{e.adbc, e.cause} }

func failed(err error) error {
	code := adbc.StatusIO
	switch {
	case errors.Is(err, aclauth.ErrIdPNotChosen):
		code = adbc.StatusInvalidArgument
	case errors.Is(err, aclauth.ErrRefused), errors.Is(err, aclauth.ErrExchangeRefused),
		errors.Is(err, aclauth.ErrSignInAgain), errors.Is(err, aclauth.ErrTokenExpired):
		code = adbc.StatusUnauthenticated
	case errors.Is(err, context.Canceled):
		code = adbc.StatusCancelled
	case errors.Is(err, context.DeadlineExceeded):
		code = adbc.StatusTimeout
	}
	return &callError{adbc: adbc.Error{Msg: "[acl] " + err.Error(), Code: code}, cause: err}
}

var errActing = refused("a connection acting for a user runs no transaction and changes no session option: " +
	"the session is the service's")

// changesSession tells the options that are the session's from those of the client's side.
func changesSession(key string) bool {
	return key == adbc.OptionKeyCurrentCatalog || key == adbc.OptionKeyCurrentDbSchema ||
		strings.HasPrefix(key, "adbc.flight.sql.session.option")
}

func (c *Conn) SetOption(key, value string) error {
	if key == OptionActAs {
		if value == "" {
			return c.ActAs(nil)
		}
		return c.ActAs(aclauth.TokenFunc(func(context.Context) (string, error) { return value, nil }))
	}
	if c.bind.acting() && (changesSession(key) || key == adbc.OptionKeyAutoCommit && value != adbc.OptionValueEnabled) {
		return errActing
	}
	if err := c.inner.(adbc.GetSetOptions).SetOption(key, value); err != nil {
		return err
	}
	if key == adbc.OptionKeyAutoCommit {
		c.transaction = value != adbc.OptionValueEnabled
	}
	return nil
}

func (c *Conn) SetOptionBytes(key string, value []byte) error {
	if key == OptionActAs {
		return c.SetOption(key, string(value))
	}
	if c.bind.acting() && changesSession(key) {
		return errActing
	}
	return c.inner.(adbc.GetSetOptions).SetOptionBytes(key, value)
}

func (c *Conn) SetOptionInt(key string, value int64) error {
	if c.bind.acting() && changesSession(key) {
		return errActing
	}
	return c.inner.(adbc.GetSetOptions).SetOptionInt(key, value)
}

func (c *Conn) SetOptionDouble(key string, value float64) error {
	if c.bind.acting() && changesSession(key) {
		return errActing
	}
	return c.inner.(adbc.GetSetOptions).SetOptionDouble(key, value)
}

func (c *Conn) GetOption(key string) (string, error) {
	if key == OptionActAs {
		return "", unreadable(key)
	}
	return c.inner.(adbc.GetSetOptions).GetOption(key)
}

func (c *Conn) GetOptionBytes(key string) ([]byte, error) {
	if key == OptionActAs {
		return nil, unreadable(key)
	}
	return c.inner.(adbc.GetSetOptions).GetOptionBytes(key)
}

func (c *Conn) GetOptionInt(key string) (int64, error) {
	return c.inner.(adbc.GetSetOptions).GetOptionInt(key)
}

func (c *Conn) GetOptionDouble(key string) (float64, error) {
	return c.inner.(adbc.GetSetOptions).GetOptionDouble(key)
}

func (c *Conn) Commit(ctx context.Context) error {
	if c.bind.acting() {
		return errActing
	}
	return c.inner.Commit(ctx)
}

func (c *Conn) Rollback(ctx context.Context) error {
	if c.bind.acting() {
		return errActing
	}
	return c.inner.Rollback(ctx)
}

// Close ends the session on the node, as the connection's own principal.
func (c *Conn) Close() error {
	c.bind.set(nil)
	return errors.Join(c.inner.Close(), c.db.Close())
}

func (c *Conn) NewStatement() (adbc.Statement, error) { return c.inner.NewStatement() }

func (c *Conn) GetInfo(ctx context.Context, codes []adbc.InfoCode) (array.RecordReader, error) {
	return c.inner.GetInfo(ctx, codes)
}

func (c *Conn) GetObjects(ctx context.Context, depth adbc.ObjectDepth, catalog, schema, table, column *string,
	tableType []string) (array.RecordReader, error) {
	return c.inner.GetObjects(ctx, depth, catalog, schema, table, column, tableType)
}

func (c *Conn) GetTableSchema(ctx context.Context, catalog, schema *string, table string) (*arrow.Schema, error) {
	return c.inner.GetTableSchema(ctx, catalog, schema, table)
}

func (c *Conn) GetTableTypes(ctx context.Context) (array.RecordReader, error) {
	return c.inner.GetTableTypes(ctx)
}

func (c *Conn) ReadPartition(ctx context.Context, partition []byte) (array.RecordReader, error) {
	return c.inner.ReadPartition(ctx, partition)
}

func (c *Conn) GetStatistics(ctx context.Context, catalog, schema, table *string, approximate bool) (array.RecordReader, error) {
	statistics, ok := c.inner.(adbc.ConnectionGetStatistics)
	if !ok {
		return nil, adbc.Error{Msg: "[acl] no statistics", Code: adbc.StatusNotImplemented}
	}
	return statistics.GetStatistics(ctx, catalog, schema, table, approximate)
}

func (c *Conn) GetStatisticNames(ctx context.Context) (array.RecordReader, error) {
	statistics, ok := c.inner.(adbc.ConnectionGetStatistics)
	if !ok {
		return nil, adbc.Error{Msg: "[acl] no statistics", Code: adbc.StatusNotImplemented}
	}
	return statistics.GetStatisticNames(ctx)
}
