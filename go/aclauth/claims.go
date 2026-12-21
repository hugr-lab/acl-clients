package aclauth

import (
	"encoding/base64"
	"encoding/json"
	"strings"
	"time"
)

// LocalIssuer is the issuer of a node's own users, whose tickets carry none.
const LocalIssuer = "local"

// Claims are what a client reads of a token, unverified: whose it is and until when. The node verifies.
type Claims struct {
	Issuer  string
	Subject string
	Expiry  time.Time // zero when the token does not say
}

// ParseClaims reads a JWT's or a node ticket's (acl1.<payload>.<mac>) claims. ok is false for an opaque token.
func ParseClaims(token string) (claims Claims, ok bool) {
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		return Claims{}, false
	}
	payload, err := base64.RawURLEncoding.DecodeString(strings.TrimRight(parts[1], "="))
	if err != nil {
		return Claims{}, false
	}
	var raw struct {
		Issuer  string  `json:"iss"`
		Subject string  `json:"sub"`
		Expiry  float64 `json:"exp"`
	}
	if json.Unmarshal(payload, &raw) != nil {
		return Claims{}, false
	}
	claims = Claims{Issuer: raw.Issuer, Subject: raw.Subject}
	if parts[0] == "acl1" {
		claims.Issuer = LocalIssuer
	}
	if raw.Expiry > 0 {
		claims.Expiry = time.Unix(int64(raw.Expiry), 0)
	}
	return claims, true
}
