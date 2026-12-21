package aclpool

import (
	"context"
	"fmt"
	"regexp"
	"sync"
	"time"

	"github.com/apache/arrow-adbc/go/adbc"
	"github.com/apache/arrow-go/v18/arrow"
	"github.com/apache/arrow-go/v18/arrow/array"
	"github.com/apache/arrow-go/v18/arrow/memory"

	"github.com/hugr-lab/acl-clients/go/aclauth"
)

// leaseUser is the token a lease's calls carry, and why it could not be had.
type leaseUser struct {
	source    aclauth.TokenSource
	exchanger *aclauth.Exchanger

	mu   sync.Mutex
	last error
}

func (u *leaseUser) Token(ctx context.Context) (string, error) {
	token, err := u.source.Token(ctx)
	switch {
	case err != nil:
	case token == "":
		err = fmt.Errorf("%w: it is empty", ErrUserToken)
	case u.exchanger != nil:
		token, err = u.exchanger.Exchange(ctx, token)
	default:
		if claims, ok := aclauth.ParseClaims(token); ok && !claims.Expiry.IsZero() && !time.Now().Before(claims.Expiry) {
			err = fmt.Errorf("%w: the user's", aclauth.ErrTokenExpired)
		}
	}
	u.mu.Lock()
	defer u.mu.Unlock()
	u.last = err
	if err != nil {
		return "", err
	}
	return token, nil
}

func (u *leaseUser) failure() error {
	if u == nil {
		return nil
	}
	u.mu.Lock()
	defer u.mu.Unlock()
	return u.last
}

// Conn is a lease: one session, exclusively, until Release. Its statements run one after another - release a reader
// before the next statement. Not safe for concurrent use.
type Conn struct {
	pool    *Pool
	session *session
	user    *leaseUser

	mu       sync.Mutex
	released bool
	lost     bool
	changed  bool // the session's state: it is not handed on
	running  int
	open     map[closer]struct{} // readers and statements the lease still holds
}

type closer interface{ end() }

// fail types an error and remembers a session that is lost.
func (c *Conn) fail(err error) error {
	err = classify(err, c.user.failure())
	if isLost(err) {
		c.mu.Lock()
		c.lost = true
		c.mu.Unlock()
	}
	return err
}

func (c *Conn) hold(x closer) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.released {
		return fmt.Errorf("aclpool: %w", ErrReleased)
	}
	if c.open == nil {
		c.open = map[closer]struct{}{}
	}
	c.open[x] = struct{}{}
	return nil
}

func (c *Conn) drop(x closer) {
	c.mu.Lock()
	defer c.mu.Unlock()
	delete(c.open, x)
}

// begin counts a call in. One that still runs when the lease is released keeps its user, and gives the session back once
// it has ended: its context is what ends it sooner.
func (c *Conn) begin() (func(), error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.released {
		return nil, fmt.Errorf("aclpool: %w", ErrReleased)
	}
	c.running++
	return func() {
		c.mu.Lock()
		c.running--
		last := c.released && c.running == 0
		c.mu.Unlock()
		if last {
			c.giveBack()
		}
	}, nil
}

// runs notes a text the pool's own lease runs: one that may change the session ends it with the lease.
func (c *Conn) runs(sql string) {
	if c.user == nil && changesSession(sql) {
		c.mu.Lock()
		c.changed = true
		c.mu.Unlock()
	}
}

// stateless is a text of one statement that leaves the session as it was. Any other may open a transaction, set, attach
// or make a temp: unsure is yes, and costs a new session.
var stateless = regexp.MustCompile(`(?i)^(?:\s|\(|--[^\r\n]*[\r\n]|/\*(?:[^*/]|\*+[^*/]|/+[^*/])*\*+/)*` +
	`(?:SELECT|FROM|WITH|VALUES|TABLE|INSERT|UPDATE|DELETE|MERGE|COPY|DESCRIBE|SUMMARIZE|SHOW|EXPLAIN)\b[^;]*[;\s]*$`)

func changesSession(sql string) bool { return !stateless.MatchString(sql) }

// Release ends what the lease left open, takes the user off the session and gives it back. Twice is once. It
// cancels nothing: while a call runs in another goroutine the session stays taken, until that call ends or its context
// does.
func (c *Conn) Release() {
	c.mu.Lock()
	if c.released {
		c.mu.Unlock()
		return
	}
	c.released = true
	running := c.running > 0
	c.mu.Unlock()
	if !running {
		c.giveBack()
	}
}

func (c *Conn) giveBack() {
	c.mu.Lock()
	open := c.open
	c.open = nil
	c.mu.Unlock()
	// under the user's token: a prepared statement is the user's to close, once its stream has ended
	for x := range open {
		if _, stream := x.(*reader); stream {
			x.end()
		}
	}
	for x := range open {
		x.end()
	}
	c.mu.Lock()
	lost, changed := c.lost, c.changed
	c.mu.Unlock()
	if lost {
		c.pool.mu.Lock()
		c.pool.stat.Replaced++
		c.pool.suspect = time.Now()
		c.pool.mu.Unlock()
	} else {
		c.session.heard = time.Now()
	}
	c.pool.put(c.session, !lost && !changed)
}

// Statement is an ADBC statement of a lease - for a bulk ingest, or anything Query and Exec do not cover. The lease
// closes it at Release.
type Statement struct {
	adbc.Statement
	conn *Conn
	once sync.Once
	err  error
}

// NewStatement makes a statement; its calls carry the lease's user.
func (c *Conn) NewStatement() (*Statement, error) {
	done, err := c.begin()
	if err != nil {
		return nil, err
	}
	defer done()
	inner, err := c.session.conn.NewStatement()
	if err != nil {
		return nil, c.fail(err)
	}
	s := &Statement{Statement: inner, conn: c}
	if err := c.hold(s); err != nil {
		_ = inner.Close()
		return nil, err
	}
	return s, nil
}

func (s *Statement) end() { _ = s.close() }

func (s *Statement) close() error {
	s.once.Do(func() { s.err = s.Statement.Close() })
	return s.err
}

func (s *Statement) Close() error {
	s.conn.drop(s)
	return s.close()
}

func (s *Statement) SetSqlQuery(sql string) error {
	s.conn.runs(sql)
	return s.Statement.SetSqlQuery(sql)
}

func (s *Statement) SetOption(key, value string) error {
	if key == adbc.OptionValueIngestTemporary && value == adbc.OptionValueEnabled {
		s.conn.runs("CREATE TEMP TABLE")
	}
	return s.Statement.SetOption(key, value)
}

func (s *Statement) Prepare(ctx context.Context) error {
	done, err := s.conn.begin()
	if err != nil {
		return err
	}
	defer done()
	return s.conn.fail(s.Statement.Prepare(ctx))
}

func (s *Statement) ExecuteQuery(ctx context.Context) (array.RecordReader, int64, error) {
	return s.query(ctx, nil)
}

func (s *Statement) ExecuteUpdate(ctx context.Context) (int64, error) {
	done, err := s.conn.begin()
	if err != nil {
		return -1, err
	}
	defer done()
	n, err := s.Statement.ExecuteUpdate(ctx)
	return n, s.conn.fail(err)
}

func (s *Statement) ExecutePartitions(ctx context.Context) (*arrow.Schema, adbc.Partitions, int64, error) {
	done, err := s.conn.begin()
	if err != nil {
		return nil, adbc.Partitions{}, -1, err
	}
	defer done()
	schema, partitions, n, err := s.Statement.ExecutePartitions(ctx)
	return schema, partitions, n, s.conn.fail(err)
}

func (s *Statement) query(ctx context.Context, after func()) (array.RecordReader, int64, error) {
	done, err := s.conn.begin()
	if err != nil {
		return nil, -1, err
	}
	defer done()
	ctx, cancel := context.WithCancel(ctx)
	inner, n, err := s.Statement.ExecuteQuery(ctx)
	if err != nil {
		cancel()
		return nil, n, s.conn.fail(err)
	}
	r := &reader{RecordReader: inner, conn: s.conn, cancel: cancel, after: after, count: 1}
	if err := s.conn.hold(r); err != nil {
		r.end()
		return nil, n, err
	}
	return r, n, nil
}

// reader ends its stream when released, read to its end or not.
type reader struct {
	array.RecordReader
	conn   *Conn
	cancel context.CancelFunc
	after  func()
	once   sync.Once

	mu    sync.Mutex
	count int
}

func (r *reader) Retain() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.count++
}

func (r *reader) Release() {
	r.mu.Lock()
	r.count--
	last := r.count == 0
	r.mu.Unlock()
	if !last {
		return
	}
	r.conn.drop(r)
	r.end()
	if r.after != nil {
		r.after()
	}
}

func (r *reader) Err() error {
	if err := r.RecordReader.Err(); err != nil {
		return r.conn.fail(err)
	}
	return nil
}

func (r *reader) end() {
	r.once.Do(func() {
		_ = r.Err() // a stream cut mid-way is a lost session, whoever looks
		r.cancel()
		r.RecordReader.Release()
	})
}

// Query runs a statement; ? takes the arguments in order. Release the reader.
func (c *Conn) Query(ctx context.Context, sql string, args ...any) (array.RecordReader, error) {
	return c.query(ctx, nil, sql, args)
}

func (c *Conn) query(ctx context.Context, after func(), sql string, args []any) (array.RecordReader, error) {
	stmt, err := c.statement(ctx, sql, args)
	if err != nil {
		return nil, err
	}
	rows, _, err := stmt.query(ctx, func() {
		_ = stmt.Close()
		if after != nil {
			after()
		}
	})
	if err != nil {
		_ = stmt.Close()
		return nil, err
	}
	return rows, nil
}

// Exec runs a statement and answers the rows it changed, -1 when the node does not say.
func (c *Conn) Exec(ctx context.Context, sql string, args ...any) (int64, error) {
	stmt, err := c.statement(ctx, sql, args)
	if err != nil {
		return 0, err
	}
	defer stmt.Close()
	return stmt.ExecuteUpdate(ctx)
}

func (c *Conn) statement(ctx context.Context, sql string, args []any) (*Statement, error) {
	stmt, err := c.NewStatement()
	if err != nil {
		return nil, err
	}
	fail := func(err error) (*Statement, error) {
		_ = stmt.Close()
		return nil, c.fail(err)
	}
	if err := stmt.SetSqlQuery(sql); err != nil {
		return fail(err)
	}
	if len(args) == 0 {
		return stmt, nil
	}
	record, err := bind(args)
	if err != nil {
		return fail(err)
	}
	defer record.Release()
	if err := stmt.Prepare(ctx); err != nil {
		_ = stmt.Close()
		return nil, err
	}
	if err := stmt.Bind(ctx, record); err != nil {
		return fail(err)
	}
	return stmt, nil
}

// SetSessionOption sets an ADBC option of the session (the current catalog or schema, autocommit). A lease acting for
// a user has none: the session is the pool's. A session so changed ends with the lease.
func (c *Conn) SetSessionOption(key, value string) error {
	if c.user != nil {
		return fmt.Errorf("aclpool: %w: %s", ErrSessionState, key)
	}
	done, err := c.begin()
	if err != nil {
		return err
	}
	defer done()
	c.mu.Lock()
	c.changed = true
	c.mu.Unlock()
	return c.fail(c.session.conn.SetOption(key, value))
}

func bind(args []any) (arrow.RecordBatch, error) {
	fields := make([]arrow.Field, len(args))
	columns := make([]arrow.Array, len(args))
	defer func() {
		for _, column := range columns {
			if column != nil {
				column.Release()
			}
		}
	}()
	for i, arg := range args {
		column, err := value(arg)
		if err != nil {
			return nil, fmt.Errorf("aclpool: argument %d: %w", i+1, err)
		}
		columns[i] = column
		fields[i] = arrow.Field{Name: fmt.Sprint(i + 1), Type: column.DataType(), Nullable: true}
	}
	return array.NewRecordBatch(arrow.NewSchema(fields, nil), columns, 1), nil
}

func one[T any, B interface {
	array.Builder
	Append(T)
}](builder B, v T) arrow.Array {
	defer builder.Release()
	builder.Append(v)
	return builder.NewArray()
}

func value(arg any) (arrow.Array, error) {
	mem := memory.DefaultAllocator
	switch v := arg.(type) {
	case nil:
		return array.NewNull(1), nil
	case bool:
		return one(array.NewBooleanBuilder(mem), v), nil
	case int:
		return one(array.NewInt64Builder(mem), int64(v)), nil
	case int8:
		return one(array.NewInt8Builder(mem), v), nil
	case int16:
		return one(array.NewInt16Builder(mem), v), nil
	case int32:
		return one(array.NewInt32Builder(mem), v), nil
	case int64:
		return one(array.NewInt64Builder(mem), v), nil
	case uint:
		return one(array.NewUint64Builder(mem), uint64(v)), nil
	case uint8:
		return one(array.NewUint8Builder(mem), v), nil
	case uint16:
		return one(array.NewUint16Builder(mem), v), nil
	case uint32:
		return one(array.NewUint32Builder(mem), v), nil
	case uint64:
		return one(array.NewUint64Builder(mem), v), nil
	case float32:
		return one(array.NewFloat32Builder(mem), v), nil
	case float64:
		return one(array.NewFloat64Builder(mem), v), nil
	case string:
		return one(array.NewStringBuilder(mem), v), nil
	case []byte:
		return one[[]byte](array.NewBinaryBuilder(mem, arrow.BinaryTypes.Binary), v), nil
	case time.Time:
		stamp, err := arrow.TimestampFromTime(v.UTC(), arrow.Microsecond)
		if err != nil {
			return nil, err
		}
		return one(array.NewTimestampBuilder(mem, &arrow.TimestampType{Unit: arrow.Microsecond, TimeZone: "UTC"}), stamp), nil
	}
	return nil, fmt.Errorf("a %T is not bound here: use NewStatement and Bind", arg)
}
