// Package acladbc is an ADBC driver for duckdb-acl nodes: arrow-adbc's Flight SQL driver with the platform's sign-in
// (spec 019). Its options are the Flight SQL driver's own and the acl.* below; [Open] opens a connection without them.
package acladbc

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"log/slog"
	"maps"
	"strings"
	"sync"

	"github.com/apache/arrow-adbc/go/adbc"
	"github.com/apache/arrow-adbc/go/driver/flightsql"
	"github.com/apache/arrow-go/v18/arrow/memory"

	"github.com/hugr-lab/acl-clients/go/aclauth"
)

// The driver's options, set on the database.
const (
	OptionFlow    = "acl.flow"    // auto, authcode, device, password, client_credentials, workload, token
	OptionIssuer  = "acl.issuer"  // the door's name for the issuer, or its URL
	OptionClient  = "acl.client"  // the door's name for the client, or its client id
	OptionScope   = "acl.scope"   // what to ask the identity provider for
	OptionAccount = "acl.account" // whose a password is: auto, native, idp
	OptionToken   = "acl.token"
	OptionCAFile  = "acl.ca_file"

	// where a client's secret, or a password that is not given as `password`, is read
	OptionSecretFile = "acl.secret_file"
	OptionSecretEnv  = "acl.secret_env"

	OptionWorkloadSource    = "acl.workload.source" // file, gcp, azure, aws
	OptionWorkloadTokenFile = "acl.workload.token_file"
	OptionWorkloadAudience  = "acl.workload.audience"
	OptionWorkloadIdentity  = "acl.workload.identity" // Azure: a user-assigned identity's client id
	OptionWorkloadUse       = "acl.workload.use"      // bearer, assertion

	// a service pool's: users' tokens exchanged at the identity provider before they are sent
	OptionExchangeAudience         = "acl.exchange.audience"
	OptionExchangeClient           = "acl.exchange.client"
	OptionExchangeScope            = "acl.exchange.scope"
	OptionExchangeSecretFile       = "acl.exchange.secret_file"
	OptionExchangeSecretEnv        = "acl.exchange.secret_env"
	OptionExchangeTokenFile        = "acl.exchange.token_file" // a workload's token as the client's assertion
	OptionExchangeSubjectTokenType = "acl.exchange.subject_token_type"
	OptionExchangeParamPrefix      = "acl.exchange.param."
)

// OptionActAs is a connection's option, for a service's pool: the user's token for every later call; empty clears it.
const OptionActAs = "acl.act_as"

// Flows of OptionFlow.
const (
	FlowAuto              = "auto"
	FlowBrowser           = "authcode"
	FlowDevice            = "device"
	FlowPassword          = "password"
	FlowClientCredentials = "client_credentials"
	FlowWorkload          = "workload"
	FlowToken             = "token"
)

var options = map[string]bool{OptionFlow: true, OptionIssuer: true, OptionClient: true, OptionScope: true,
	OptionAccount: true, OptionToken: true, OptionCAFile: true, OptionSecretFile: true, OptionSecretEnv: true,
	OptionWorkloadSource: true, OptionWorkloadTokenFile: true, OptionWorkloadAudience: true, OptionWorkloadIdentity: true,
	OptionWorkloadUse: true, OptionExchangeAudience: true, OptionExchangeClient: true, OptionExchangeScope: true,
	OptionExchangeSecretFile: true, OptionExchangeSecretEnv: true, OptionExchangeTokenFile: true,
	OptionExchangeSubjectTokenType: true}

// secretOptions are never answered by GetOption.
var secretOptions = map[string]bool{OptionToken: true, adbc.OptionKeyPassword: true, OptionActAs: true}

func unreadable(key string) error {
	return adbc.Error{Msg: "[acl] " + key + " is not readable", Code: adbc.StatusNotFound}
}

// Driver is the ADBC driver. Sign-ins are kept in its memory: another database with the same options reuses them.
type Driver struct {
	alloc  memory.Allocator
	prompt aclauth.Prompt

	mu      sync.Mutex
	signIns map[string]*aclauth.Renewing
	clouds  map[string]func(audience string) aclauth.Source
}

var _ adbc.Driver = (*Driver)(nil)

// NewDriver makes a driver; alloc may be nil.
func NewDriver(alloc memory.Allocator) *Driver {
	if alloc == nil {
		alloc = memory.DefaultAllocator
	}
	return &Driver{alloc: alloc, signIns: map[string]*aclauth.Renewing{}, clouds: map[string]func(string) aclauth.Source{}}
}

// WithPrompt sets how a person is asked to sign in.
func (d *Driver) WithPrompt(prompt aclauth.Prompt) *Driver {
	d.prompt = prompt
	return d
}

// WithWorkloadSource adds a value of acl.workload.source - a cloud whose SDK this module does not carry (aws).
func (d *Driver) WithWorkloadSource(name string, source func(audience string) aclauth.Source) *Driver {
	d.clouds[name] = source
	return d
}

type database struct {
	driver    *Driver
	config    Config
	key       string // of the driver's kept sign-ins; empty: not kept
	principal *aclauth.Renewing
	options   map[string]string

	mu   sync.Mutex // guards what is set after the start
	base adbc.Database
}

var (
	_ adbc.Database        = (*database)(nil)
	_ adbc.GetSetOptions   = (*database)(nil)
	_ adbc.DatabaseLogging = (*database)(nil)
)

// NewDatabase reads the options. It signs nobody in: the first connection does.
func (d *Driver) NewDatabase(opts map[string]string) (adbc.Database, error) {
	db := &database{driver: d}
	if err := db.configure(opts); err != nil {
		return nil, err
	}
	return db, nil
}

func (db *database) configure(all map[string]string) error {
	own, passed := map[string]string{}, map[string]string{}
	exchangeParams := map[string]string{}
	for key, value := range all {
		switch {
		case options[key], key == adbc.OptionKeyURI, key == adbc.OptionKeyUsername, key == adbc.OptionKeyPassword,
			key == flightsql.OptionSSLSkipVerify:
			own[key] = value
		case strings.HasPrefix(key, OptionExchangeParamPrefix):
			exchangeParams[strings.TrimPrefix(key, OptionExchangeParamPrefix)] = value
		case strings.HasPrefix(key, "acl."):
			return invalid("unknown database option " + key)
		case key == flightsql.OptionAuthorizationHeader, strings.HasPrefix(key, "adbc.flight.sql.oauth."),
			strings.EqualFold(key, flightsql.OptionRPCCallHeaderPrefix+"authorization"):
			return invalid(key + ": this driver signs in itself - see acl.flow (a token you have is acl.token)")
		default:
			passed[key] = value
		}
	}
	switch own[flightsql.OptionSSLSkipVerify] {
	case "", adbc.OptionValueEnabled, adbc.OptionValueDisabled:
	default:
		return invalid(flightsql.OptionSSLSkipVerify + " is true or false")
	}
	door := aclauth.Door{URI: own[adbc.OptionKeyURI], CAFile: own[OptionCAFile],
		SkipVerify: own[flightsql.OptionSSLSkipVerify] == adbc.OptionValueEnabled}
	if err := door.Validate(); err != nil {
		return invalid(err.Error())
	}
	principal, err := db.driver.principal(door, own)
	if err != nil {
		return err
	}
	exchanger, err := db.driver.exchanger(door, own, exchangeParams)
	if err != nil {
		return err
	}
	config := Config{Door: door, Principal: principal, UserTokens: exchanger, Options: passed, Allocator: db.driver.alloc,
		Logger: db.config.Logger}
	base, err := newDatabase(config) // the Flight SQL driver judges its own options now, not at the first connection
	if err != nil {
		return err
	}
	if db.base != nil {
		_ = db.base.Close()
	}
	db.base, db.config, db.options, db.principal = base, config, all, principal
	db.key = signInKey(own)
	return nil
}

// signInKey is who signs in where and how; a password or a token is in it by its hash.
func signInKey(own map[string]string) string {
	h := sha256.New()
	for _, key := range []string{adbc.OptionKeyURI, flightsql.OptionSSLSkipVerify, adbc.OptionKeyUsername,
		adbc.OptionKeyPassword, OptionFlow, OptionIssuer, OptionClient, OptionScope, OptionAccount, OptionToken, OptionCAFile,
		OptionSecretFile, OptionSecretEnv, OptionWorkloadSource, OptionWorkloadTokenFile, OptionWorkloadAudience,
		OptionWorkloadIdentity, OptionWorkloadUse} {
		fmt.Fprintf(h, "%d:%s", len(own[key]), own[key])
	}
	return hex.EncodeToString(h.Sum(nil))
}

func secretOf(file, env string) (aclauth.Source, error) {
	switch {
	case file != "" && env != "":
		return nil, invalid("a secret is read from a file or from an environment variable, not both")
	case file != "":
		return aclauth.File(file), nil
	case env != "":
		return aclauth.Env(env), nil
	}
	return nil, nil
}

func (d *Driver) workload(own map[string]string) (aclauth.Source, error) {
	name, audience := own[OptionWorkloadSource], own[OptionWorkloadAudience]
	if name == "" && own[OptionWorkloadTokenFile] != "" {
		name = "file"
	}
	switch name {
	case "file":
		if own[OptionWorkloadTokenFile] == "" {
			return nil, invalid("the workload source file needs " + OptionWorkloadTokenFile)
		}
		return aclauth.File(own[OptionWorkloadTokenFile]), nil
	case "":
		return nil, nil
	}
	cloud := d.clouds[name]
	switch {
	case name == "gcp":
		cloud = aclauth.GCP
	case name == "azure":
		cloud = func(audience string) aclauth.Source { return aclauth.Azure(audience, own[OptionWorkloadIdentity]) }
	case cloud == nil:
		return nil, invalid("unknown workload source " + name)
	}
	if audience == "" {
		return nil, invalid("the workload source " + name + " needs " + OptionWorkloadAudience)
	}
	return cloud(audience), nil
}

func flowOf(own map[string]string, secret, workload aclauth.Source) string {
	switch {
	case own[OptionFlow] != "" && own[OptionFlow] != FlowAuto:
		return own[OptionFlow]
	case own[OptionToken] != "":
		return FlowToken
	case own[adbc.OptionKeyUsername] != "":
		return FlowPassword
	case workload != nil:
		return FlowWorkload
	case secret != nil:
		return FlowClientCredentials
	case aclauth.CanOpenBrowser():
		return FlowBrowser
	}
	return FlowDevice
}

func (d *Driver) principal(door aclauth.Door, own map[string]string) (*aclauth.Renewing, error) {
	secret, err := secretOf(own[OptionSecretFile], own[OptionSecretEnv])
	if err != nil {
		return nil, err
	}
	workload, err := d.workload(own)
	if err != nil {
		return nil, err
	}
	idp, err := aclauth.NewIdP(door, own[OptionIssuer])
	if err != nil {
		return nil, invalid(err.Error())
	}
	flow := flowOf(own, secret, workload)
	person := aclauth.PersonConfig{IdP: idp, Client: own[OptionClient], Scope: own[OptionScope], Prompt: d.prompt}
	switch flow {
	case FlowToken:
		if own[OptionToken] == "" {
			return nil, invalid("the flow token needs " + OptionToken)
		}
		token := own[OptionToken]
		return aclauth.Workload(aclauth.Func("the option "+OptionToken,
			func(context.Context) (string, error) { return token, nil })), nil
	case FlowPassword:
		password := secret
		if value, given := own[adbc.OptionKeyPassword]; given {
			if secret != nil {
				return nil, invalid("the password is given and also read from a source")
			}
			password = aclauth.Func("the option password", func(context.Context) (string, error) { return value, nil })
		}
		if own[adbc.OptionKeyUsername] == "" || password == nil {
			return nil, invalid("the flow password needs username and password")
		}
		account := aclauth.Account(own[OptionAccount])
		switch account {
		case "", aclauth.AccountAuto, aclauth.AccountNative, aclauth.AccountIdP:
		default:
			return nil, invalid(OptionAccount + " is auto, native or idp")
		}
		return aclauth.Password(door, aclauth.PasswordConfig{User: own[adbc.OptionKeyUsername], Password: password,
			Account: account, Issuer: own[OptionIssuer], Client: own[OptionClient]}), nil
	case FlowWorkload, FlowClientCredentials:
		if flow == FlowWorkload && workload == nil {
			return nil, invalid("the flow workload needs " + OptionWorkloadSource)
		}
		switch own[OptionWorkloadUse] {
		case "", "bearer":
			if flow == FlowWorkload {
				return aclauth.Workload(workload), nil
			}
		case "assertion":
		default:
			return nil, invalid(OptionWorkloadUse + " is bearer or assertion")
		}
		auth := aclauth.Secret(secret)
		if workload != nil {
			auth = aclauth.Assertion(workload)
		} else if secret == nil {
			return nil, invalid("the flow client_credentials needs " + OptionSecretFile + ", or a workload's identity")
		}
		if own[OptionClient] == "" && workload == nil {
			return nil, invalid("the flow client_credentials needs " + OptionClient)
		}
		return aclauth.ClientCredentials(idp, own[OptionClient], auth, own[OptionScope]), nil
	case FlowBrowser:
		return aclauth.Browser(person), nil
	case FlowDevice:
		return aclauth.Device(person), nil
	}
	return nil, invalid("unknown flow " + flow)
}

func (d *Driver) exchanger(door aclauth.Door, own, params map[string]string) (*aclauth.Exchanger, error) {
	if own[OptionExchangeAudience] == "" {
		if len(params) > 0 || own[OptionExchangeClient] != "" {
			return nil, invalid("a token exchange needs " + OptionExchangeAudience)
		}
		return nil, nil
	}
	secret, err := secretOf(own[OptionExchangeSecretFile], own[OptionExchangeSecretEnv])
	if err != nil {
		return nil, err
	}
	auth, client := aclauth.Secret(secret), own[OptionExchangeClient]
	switch {
	case own[OptionExchangeTokenFile] != "":
		auth = aclauth.Assertion(aclauth.File(own[OptionExchangeTokenFile]))
	case secret == nil: // the principal's own client
		workload, err := d.workload(own)
		if err != nil {
			return nil, err
		}
		if own[adbc.OptionKeyUsername] == "" {
			if secret, err = secretOf(own[OptionSecretFile], own[OptionSecretEnv]); err != nil {
				return nil, err
			}
		}
		if workload != nil {
			auth = aclauth.Assertion(workload)
		} else {
			auth = aclauth.Secret(secret)
		}
		if client == "" {
			client = own[OptionClient]
		}
	}
	idp, err := aclauth.NewIdP(door, own[OptionIssuer])
	if err != nil {
		return nil, invalid(err.Error())
	}
	exchanger, err := aclauth.NewExchanger(aclauth.ExchangeConfig{IdP: idp, ClientID: client, Auth: auth,
		Audience: own[OptionExchangeAudience], Scope: own[OptionExchangeScope],
		SubjectTokenType: own[OptionExchangeSubjectTokenType], Params: params})
	if err != nil {
		return nil, invalid(err.Error())
	}
	return exchanger, nil
}

const maxSignIns = 256

// signIn answers the driver's kept sign-in for these options, or keeps this one.
func (d *Driver) signIn(key string, mine *aclauth.Renewing) *aclauth.Renewing {
	d.mu.Lock()
	defer d.mu.Unlock()
	if kept, ok := d.signIns[key]; ok {
		return kept
	}
	if len(d.signIns) >= maxSignIns {
		for other := range d.signIns { // any: its connections keep it, only a new one signs in again
			delete(d.signIns, other)
			break
		}
	}
	d.signIns[key] = mine
	return mine
}

func (d *Driver) forget(key string, failed *aclauth.Renewing) {
	d.mu.Lock()
	defer d.mu.Unlock()
	if d.signIns[key] == failed {
		delete(d.signIns, key)
	}
}

func (db *database) Open(ctx context.Context) (adbc.Connection, error) {
	db.mu.Lock()
	config, key, principal := db.config, db.key, db.principal
	config.Options = maps.Clone(config.Options)
	db.mu.Unlock()
	kept := db.driver.signIn(key, principal)
	if err := kept.SignIn(ctx); err != nil {
		db.driver.forget(key, kept)
		return nil, failed(err)
	}
	config.Principal = kept
	return Open(ctx, config)
}

// SetOptions sets options together, before connections are opened.
func (db *database) SetOptions(opts map[string]string) error {
	db.mu.Lock()
	defer db.mu.Unlock()
	all := maps.Clone(db.options)
	maps.Copy(all, opts)
	return db.configure(all)
}

func (db *database) SetOption(key, value string) error {
	return db.SetOptions(map[string]string{key: value})
}

func (db *database) SetOptionBytes(key string, value []byte) error {
	return db.SetOption(key, string(value))
}

func (db *database) SetOptionInt(key string, value int64) error {
	return db.SetOption(key, fmt.Sprint(value))
}

func (db *database) SetOptionDouble(key string, value float64) error {
	return db.SetOption(key, fmt.Sprint(value))
}

func (db *database) GetOption(key string) (string, error) {
	if secretOptions[key] {
		return "", unreadable(key)
	}
	db.mu.Lock()
	defer db.mu.Unlock()
	if value, ok := db.options[key]; ok {
		return value, nil
	}
	return db.base.(adbc.GetSetOptions).GetOption(key)
}

func (db *database) GetOptionBytes(key string) ([]byte, error) {
	value, err := db.GetOption(key)
	return []byte(value), err
}

func (db *database) GetOptionInt(key string) (int64, error) {
	db.mu.Lock()
	defer db.mu.Unlock()
	return db.base.(adbc.GetSetOptions).GetOptionInt(key)
}

func (db *database) GetOptionDouble(key string) (float64, error) {
	db.mu.Lock()
	defer db.mu.Unlock()
	return db.base.(adbc.GetSetOptions).GetOptionDouble(key)
}

func (db *database) SetLogger(logger *slog.Logger) {
	db.mu.Lock()
	defer db.mu.Unlock()
	db.config.Logger = logger
}

func (db *database) Close() error { return db.base.Close() }
