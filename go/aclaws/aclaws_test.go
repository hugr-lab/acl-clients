package aclaws

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/sts"
)

func TestWebIdentity(t *testing.T) {
	t.Setenv("AWS_ACCESS_KEY_ID", "AKIDEXAMPLE")
	t.Setenv("AWS_SECRET_ACCESS_KEY", "example")
	t.Setenv("AWS_REGION", "eu-central-1")
	t.Setenv("AWS_CONFIG_FILE", "/dev/null")
	t.Setenv("AWS_SHARED_CREDENTIALS_FILE", "/dev/null")
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_ = r.ParseForm()
		if r.Form.Get("Action") != "GetWebIdentityToken" || r.Form.Get("Audience.member.1") != "hugr" ||
			r.Form.Get("SigningAlgorithm") != "RS256" || !strings.HasPrefix(r.Header.Get("Authorization"), "AWS4-HMAC-SHA256") {
			t.Errorf("form %v", r.Form)
		}
		fmt.Fprint(w, `<GetWebIdentityTokenResponse xmlns="https://sts.amazonaws.com/doc/2011-06-15/"><GetWebIdentityTokenResult>`+
			`<WebIdentityToken>aws-token</WebIdentityToken><Expiration>2030-01-01T00:00:00Z</Expiration>`+
			`</GetWebIdentityTokenResult></GetWebIdentityTokenResponse>`)
	}))
	defer server.Close()
	got, err := source("hugr", func(o *sts.Options) { o.BaseEndpoint = aws.String(server.URL) }).Read(t.Context())
	if err != nil || got != "aws-token" {
		t.Errorf("%q %v", got, err)
	}
	if _, err := WebIdentity("").Read(t.Context()); err == nil {
		t.Error("no audience")
	}
}
