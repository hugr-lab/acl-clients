package aclauth

import (
	"context"
	"errors"
	"fmt"
	"os"
	"strings"
)

// Source is where a credential is read. It is read again at each use, so whatever rotates the credential needs no
// restart. String names the place, never the value.
type Source interface {
	Read(ctx context.Context) (string, error)
	String() string
}

type fileSource string

// File reads the credential from a file: a projected service account token, a secret Vault or OpenBao renders.
func File(path string) Source { return fileSource(path) }

func (f fileSource) Read(context.Context) (string, error) {
	data, err := os.ReadFile(string(f))
	if err != nil {
		return "", err // names the path, not the content
	}
	return nonEmpty(string(data), f)
}

func (f fileSource) String() string { return "file " + string(f) }

type envSource string

// Env reads the credential from an environment variable - for a developer's machine.
func Env(name string) Source { return envSource(name) }

func (e envSource) Read(context.Context) (string, error) { return nonEmpty(os.Getenv(string(e)), e) }
func (e envSource) String() string                       { return "environment variable " + string(e) }

type funcSource struct {
	name string
	read func(ctx context.Context) (string, error)
}

// Func reads the credential by the caller's own function; name is what errors call it.
func Func(name string, read func(ctx context.Context) (string, error)) Source {
	return funcSource{name: name, read: read}
}

func (f funcSource) Read(ctx context.Context) (string, error) {
	value, err := f.read(ctx)
	if err != nil {
		return "", err
	}
	return nonEmpty(value, f)
}

func (f funcSource) String() string { return f.name }

func nonEmpty(value string, from Source) (string, error) {
	value = strings.TrimRight(value, "\r\n")
	if value == "" {
		return "", fmt.Errorf("%s holds no credential", from)
	}
	return value, nil
}

var errNoSource = errors.New("no credential source is set")
