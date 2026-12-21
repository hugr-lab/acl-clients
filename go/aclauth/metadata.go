package aclauth

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"
)

// a cloud's metadata endpoint is the machine's own: no proxy, a short wait
var metadataClient = noRedirects(&http.Transport{Proxy: nil, MaxIdleConns: 2, IdleConnTimeout: time.Minute}, 10*time.Second)

// GCP asks Google's metadata server for the service account's identity token (GCE, GKE, Cloud Run, Functions).
func GCP(audience string) Source {
	return Func("the GCP metadata server", func(ctx context.Context) (string, error) {
		if audience == "" {
			return "", errors.New("a GCP identity token needs an audience")
		}
		host := os.Getenv("GCE_METADATA_HOST")
		if host == "" {
			host = "metadata.google.internal"
		}
		body, err := askMetadata(ctx, "GCP", "http://"+host+"/computeMetadata/v1/instance/service-accounts/default/identity",
			url.Values{"audience": {audience}, "format": {"full"}}, "Metadata-Flavor", "Google")
		return strings.TrimSpace(string(body)), err
	})
}

// Azure asks for the managed identity's Entra token for an application (its App ID URI or client id): IDENTITY_ENDPOINT
// where the platform sets one (App Service, Container Apps, Functions), else IMDS. clientID picks a user-assigned
// identity; empty is the only one.
func Azure(resource, clientID string) Source {
	return Func("the Azure managed identity endpoint", func(ctx context.Context) (string, error) {
		if resource == "" {
			return "", errors.New("an Azure managed identity token needs an audience")
		}
		query := url.Values{"resource": {resource}}
		setIf(query, "client_id", clientID)
		endpoint, header, value := "http://169.254.169.254/metadata/identity/oauth2/token", "Metadata", "true"
		if own := os.Getenv("IDENTITY_ENDPOINT"); own != "" {
			endpoint, header, value = own, "X-IDENTITY-HEADER", os.Getenv("IDENTITY_HEADER")
			query.Set("api-version", "2019-08-01")
		} else {
			query.Set("api-version", "2018-02-01")
		}
		body, err := askMetadata(ctx, "Azure", endpoint, query, header, value)
		if err != nil {
			return "", err
		}
		var out answer
		if json.Unmarshal(body, &out) != nil {
			return "", errors.New("the Azure managed identity endpoint answered no JSON")
		}
		return out.AccessToken, nil
	})
}

func askMetadata(ctx context.Context, cloud, endpoint string, query url.Values, header, value string) ([]byte, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint+"?"+query.Encode(), nil)
	if err != nil {
		return nil, err
	}
	request.Header.Set(header, value)
	status, body, err := do(metadataClient, request)
	if err != nil {
		return nil, fmt.Errorf("the %s metadata endpoint: %w", cloud, err)
	}
	if status != http.StatusOK {
		return nil, fmt.Errorf("the %s metadata endpoint answered HTTP %d", cloud, status)
	}
	return body, nil
}
