// Package aclauth signs a program in to a duckdb-acl node: it asks the node's door which identity provider it trusts,
// obtains the bearer the node accepts - a workload's own token, client credentials, a password judged by the door, a
// person's browser or device sign-in - keeps it fresh, and exchanges a user's token for the platform's
// (specs 018 and 019).
//
// Every credential is a [Source]: the place it is read from, read again at each sign-in. Tokens live in memory only.
// No error, String method or log line of this package carries a token, a password or a secret.
package aclauth
