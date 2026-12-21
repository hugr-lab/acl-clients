// Package aclaws is AWS as a workload's identity source: a JWT for the workload's IAM role from STS
// GetWebIdentityToken (IAM outbound identity federation). A module of its own: it alone carries the AWS SDK.
package aclaws

import (
	"context"
	"errors"
	"fmt"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/config"
	"github.com/aws/aws-sdk-go-v2/service/sts"

	"github.com/hugr-lab/acl-clients/go/aclauth"
)

const lifetimeSeconds = 900

// WebIdentity asks STS for the role's token for an audience, with the SDK's own credentials (IRSA, EKS Pod Identity,
// ECS, EC2, Lambda). The account has to have outbound identity federation on.
func WebIdentity(audience string) aclauth.Source { return source(audience, nil) }

func source(audience string, options func(*sts.Options)) aclauth.Source {
	return aclauth.Func("AWS STS GetWebIdentityToken", func(ctx context.Context) (string, error) {
		if audience == "" {
			return "", errors.New("an AWS web identity token needs an audience")
		}
		cfg, err := config.LoadDefaultConfig(ctx)
		if err != nil {
			return "", fmt.Errorf("the AWS configuration: %w", err)
		}
		var optFns []func(*sts.Options)
		if options != nil {
			optFns = append(optFns, options)
		}
		out, err := sts.NewFromConfig(cfg, optFns...).GetWebIdentityToken(ctx, &sts.GetWebIdentityTokenInput{
			Audience: []string{audience}, SigningAlgorithm: aws.String("RS256"), DurationSeconds: aws.Int32(lifetimeSeconds)})
		if err != nil {
			return "", err
		}
		return aws.ToString(out.WebIdentityToken), nil
	})
}
